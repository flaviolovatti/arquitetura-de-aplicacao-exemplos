package exemplos.saga;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.FalhaDefinitiva;
import exemplos.saga.Portas.FalhaTransitoria;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;
import exemplos.saga.Transferencia.Estado;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.Transferencia.Status;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Saga orquestrada, escrita à mão. Um orquestrador conduz os passos em ordem, grava o estado
 * depois de cada um e, se um passo falhar de vez antes do ponto sem volta, desfaz os
 * anteriores com compensações, na ordem inversa.
 *
 * <p>Os passos têm três naturezas (terminologia de Chris Richardson, "Microservices Patterns"):
 * <ul>
 *   <li><b>compensáveis</b>: podem ser desfeitos (reservar → liberar; debitar → estornar);</li>
 *   <li><b>pivô</b>: o ponto sem volta; se ele der certo, a saga vai até o fim (creditar);</li>
 *   <li><b>repetíveis</b>: depois do pivô, só podem ir para a frente, com retry até dar (ledger).</li>
 * </ul>
 *
 * <p>Este orquestrador é propositalmente pequeno. Ele mostra o que um motor de execução durável
 * (Temporal, no módulo app-temporal) faz por você: persistir o estado, retomar depois de uma
 * queda, repetir com backoff, controlar prazos. Escrever isso à mão para uma saga é didático;
 * para vinte, é um produto.
 */
public final class Orquestrador {

    /** Onde o estado das sagas fica gravado. Em produção, uma tabela. */
    public static final class RepositorioDeSagas {
        private final Map<String, Estado> sagas = new ConcurrentHashMap<>();

        public void salvar(Estado e) {
            sagas.put(e.pedido.id(), e.copia());
        }

        public Optional<Estado> buscar(String id) {
            return Optional.ofNullable(sagas.get(id)).map(Estado::copia);
        }

        public List<Estado> inacabadas() {
            return sagas.values().stream().filter(e -> e.status == Status.EM_ANDAMENTO || e.status == Status.COMPENSANDO)
                    .map(Estado::copia).toList();
        }
    }

    /** Simula o processo morrendo (kill -9): não é uma exceção que o código trata. */
    public static final class QuedaDoProcesso extends Error {
        private static final long serialVersionUID = 1L;
    }

    enum Natureza { COMPENSAVEL, PIVO, REPETIVEL }

    record Passo(String nome, Natureza natureza) {}

    static final List<Passo> PASSOS = List.of(
            new Passo("reservar", Natureza.COMPENSAVEL),
            new Passo("debitar", Natureza.COMPENSAVEL),
            new Passo("creditar", Natureza.PIVO),
            new Passo("lancar", Natureza.REPETIVEL),
            // O débito já aparece no saldo do banco: a reserva na Risk Engine pode ser encerrada.
            new Passo("encerrarReserva", Natureza.REPETIVEL));

    private final Risco risco;
    private final Bancos bancos;
    private final Ledger ledger;
    private final RepositorioDeSagas repositorio;
    private final int tentativas;
    /** Para a demo: índice do passo depois do qual o processo "cai" antes de gravar o estado (-1 = nunca). */
    public volatile int cairDepoisDoPasso = -1;

    public Orquestrador(Risco risco, Bancos bancos, Ledger ledger, RepositorioDeSagas repositorio, int tentativas) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
        this.repositorio = repositorio;
        this.tentativas = tentativas;
    }

    public Estado iniciar(Pedido pedido) {
        Estado e = new Estado(pedido);
        repositorio.salvar(e);
        return conduzir(e);
    }

    /** Retoma uma saga a partir do último estado gravado (por exemplo, ao reiniciar o serviço). */
    public Estado retomar(String id) {
        return conduzir(repositorio.buscar(id).orElseThrow());
    }

    // <regiao conduzir>
    private Estado conduzir(Estado e) {
        while (e.status == Status.EM_ANDAMENTO && e.proximoPasso < PASSOS.size()) {
            Passo passo = PASSOS.get(e.proximoPasso);
            try {
                executarComRetry(passo, e);
            } catch (FalhaDefinitiva | FalhaTransitoria falha) {
                if (passo.natureza() == Natureza.REPETIVEL) {
                    // Depois do pivô não se desfaz nada: fica em andamento para ser retomada.
                    e.historico.add("passo %s ainda falhando (%s); será retomado".formatted(passo.nome(), falha.getMessage()));
                    repositorio.salvar(e);
                    return e;
                }
                e.motivoDaFalha = passo.nome() + ": " + falha.getMessage();
                e.status = Status.COMPENSANDO;
                e.historico.add("falhou em " + passo.nome() + " -> compensando");
                repositorio.salvar(e);
                break;
            }
            if (e.proximoPasso == cairDepoisDoPasso) {
                cairDepoisDoPasso = -1;
                throw new QuedaDoProcesso(); // o passo aconteceu, mas o estado não foi gravado
            }
            e.proximoPasso++;
            e.historico.add("ok: " + passo.nome());
            repositorio.salvar(e);                 // grava DEPOIS de cada passo
        }
        if (e.status == Status.COMPENSANDO) {
            compensar(e);
        } else if (e.proximoPasso == PASSOS.size()) {
            e.status = Status.CONCLUIDA;
            repositorio.salvar(e);
        }
        return e;
    }
    // </regiao conduzir>

    private void executarComRetry(Passo passo, Estado e) {
        FalhaTransitoria ultima = null;
        int limite = passo.natureza() == Natureza.REPETIVEL ? tentativas * 2 : tentativas;
        for (int i = 0; i < limite; i++) {
            try {
                executar(passo.nome(), e);
                return;
            } catch (FalhaTransitoria t) {
                ultima = t;
                dormir(5L << i); // backoff exponencial curto (a demo não quer esperar)
            }
        }
        throw ultima;
    }

    private void executar(String passo, Estado e) {
        Pedido p = e.pedido;
        switch (passo) {
            case "reservar" -> e.idReserva = risco.reservar(e.chave(passo), p.bancoOrigem(), p.contaOrigem(), p.centavos());
            case "debitar" -> e.idDebito = bancos.debitar(e.chave(passo), p.bancoOrigem(), p.contaOrigem(), p.centavos());
            case "creditar" -> e.idCredito = bancos.creditar(e.chave(passo), p.bancoDestino(), p.contaDestino(), p.centavos());
            case "lancar" -> ledger.lancar(e.chave(passo), p.bancoOrigem() + "/" + p.contaOrigem(), p.bancoDestino() + "/" + p.contaDestino(), p.centavos());
            case "encerrarReserva" -> { risco.liberar(e.chave(passo), e.idReserva); e.idReserva = null; }
            default -> throw new IllegalStateException(passo);
        }
    }

    // <regiao compensar>
    /**
     * Desfaz, na ordem inversa, os passos compensáveis que chegaram a ser feitos. Compensações
     * também podem falhar e também são repetidas; se mesmo assim não derem certo, a saga fica
     * FALHOU e precisa de gente (é o "dead letter" de uma saga).
     */
    private void compensar(Estado e) {
        try {
            if (e.idDebito != null) {
                repetirAteDar(() -> bancos.estornar(e.chave("estornar"), e.pedido.bancoOrigem(), e.idDebito));
                e.historico.add("compensado: estorno do débito " + e.idDebito);
                e.idDebito = null;
                repositorio.salvar(e);
            }
            if (e.idReserva != null) {
                repetirAteDar(() -> risco.liberar(e.chave("liberar"), e.idReserva));
                e.historico.add("compensado: reserva " + e.idReserva + " liberada");
                e.idReserva = null;
                repositorio.salvar(e);
            }
            e.status = Status.COMPENSADA;
        } catch (RuntimeException falhaNaCompensacao) {
            e.status = Status.FALHOU;
            e.historico.add("COMPENSAÇÃO FALHOU, precisa de intervenção: " + falhaNaCompensacao.getMessage());
        }
        repositorio.salvar(e);
    }
    // </regiao compensar>

    private void repetirAteDar(Runnable r) {
        RuntimeException ultima = null;
        for (int i = 0; i < tentativas * 3; i++) {
            try {
                r.run();
                return;
            } catch (FalhaTransitoria t) {
                ultima = t;
                dormir(5L << Math.min(i, 6));
            }
        }
        throw ultima;
    }

    private static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

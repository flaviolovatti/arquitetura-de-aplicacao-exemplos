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
import java.util.function.Supplier;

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
 * <p>Como se liga aos outros arquivos: recebe as {@link Portas} (implementadas por
 * {@link Falsos} na demo e nos testes), grava um {@link Transferencia.Estado} no
 * {@link RepositorioDeSagas} depois de cada passo e é exercitado por {@link SagaDemo} e
 * {@code OrquestradorTest}. {@link SagaIngenua} é a versão "antes", sem nada disso.
 *
 * <p>Este orquestrador é propositalmente pequeno. Ele mostra o que um motor de execução durável
 * (Temporal, no módulo app-temporal) faz por você: persistir o estado, retomar depois de uma
 * queda, repetir com backoff, controlar prazos. Escrever isso à mão para uma saga é didático;
 * para vinte, é um produto.
 */
public final class Orquestrador {

    /**
     * Onde o estado das sagas fica gravado. Em produção, uma tabela. Guarda e devolve
     * <em>cópias</em>: assim o que está "no banco" só muda quando alguém chama {@link #salvar},
     * como num banco de dados de verdade. Se guardasse a própria referência, uma alteração em
     * memória feita pouco antes da queda apareceria "gravada" sem ter sido, e a demo da queda
     * não provaria nada.
     */
    public static final class RepositorioDeSagas {
        private final Map<String, Estado> sagas = new ConcurrentHashMap<>();

        /** Grava (ou sobrescreve) o estado da saga, pela id do pedido. */
        public void salvar(Estado e) {
            sagas.put(e.pedido.id(), e.copia());
        }

        /** Lê o último estado gravado da saga, se existir. */
        public Optional<Estado> buscar(String id) {
            return Optional.ofNullable(sagas.get(id)).map(Estado::copia);
        }

        /**
         * Sagas que não chegaram a um estado final. É o que um serviço lê ao subir, para retomar
         * o que ficou pela metade quando a instância anterior morreu.
         */
        public List<Estado> inacabadas() {
            return sagas.values().stream().filter(e -> e.status == Status.EM_ANDAMENTO || e.status == Status.COMPENSANDO)
                    .map(Estado::copia).toList();
        }
    }

    /**
     * Simula o processo morrendo (kill -9): não é uma exceção que o código trata. Estende
     * {@code Error}, e não {@code RuntimeException}, justamente para passar por cima dos
     * {@code catch (RuntimeException ...)} do caminho, como uma morte de verdade passaria.
     */
    public static final class QuedaDoProcesso extends Error {
        private static final long serialVersionUID = 1L; // exigido pelo -Xlint:all, pois Error é Serializable
    }

    /** A natureza de um passo decide o que fazer quando ele falha (veja o comentário da classe). */
    enum Natureza { COMPENSAVEL, PIVO, REPETIVEL }

    /** record: classe imutável com construtor, getters ({@code nome()}), equals e hashCode gerados. */
    record Passo(String nome, Natureza natureza) {}

    /**
     * A ordem da saga. A ordem é a decisão de projeto mais importante: tudo o que pode ser recusado
     * por regra de negócio (saldo, conta de destino) vem antes do pivô; depois dele, só passos
     * que falham por indisponibilidade e podem ser repetidos até dar.
     */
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
    private final int tentativas; // tentativas por passo antes de desistir (as repetíveis ganham o dobro)
    /**
     * Para a demo: índice do passo depois do qual o processo "cai" antes de gravar o estado (-1 = nunca).
     * volatile: garante que a escrita feita por uma thread é vista pelas outras.
     */
    public volatile int cairDepoisDoPasso = -1;

    /** Monta o orquestrador com as portas, o repositório e o número de tentativas por passo. */
    public Orquestrador(Risco risco, Bancos bancos, Ledger ledger, RepositorioDeSagas repositorio, int tentativas) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
        this.repositorio = repositorio;
        this.tentativas = tentativas;
    }

    /**
     * Começa uma saga nova. O estado inicial é gravado ANTES do primeiro passo: se o processo cair
     * durante a reserva, a saga já existe no repositório e será encontrada na retomada.
     */
    public Estado iniciar(Pedido pedido) {
        Estado e = new Estado(pedido);
        repositorio.salvar(e);
        return conduzir(e);
    }

    /** Retoma uma saga a partir do último estado gravado (por exemplo, ao reiniciar o serviço). */
    public Estado retomar(String id) {
        return conduzir(repositorio.buscar(id).orElseThrow());
    }

    /**
     * O laço central: executa o próximo passo, grava, repete. Serve tanto para uma saga nova
     * quanto para uma retomada, porque tudo o que ele precisa saber está no {@code Estado}.
     */
    // <regiao conduzir>
    private Estado conduzir(Estado e) {
        while (e.status == Status.EM_ANDAMENTO && e.proximoPasso < PASSOS.size()) {
            Passo passo = PASSOS.get(e.proximoPasso);
            try {
                executarComRetry(passo, e);
            } catch (FalhaDefinitiva | FalhaTransitoria falha) { // multi-catch: um bloco para os dois tipos
                if (passo.natureza() == Natureza.REPETIVEL) {
                    // Depois do pivô não se desfaz nada: fica em andamento para ser retomada.
                    e.historico.add("passo %s ainda falhando (%s); será retomado".formatted(passo.nome(), falha.getMessage()));
                    repositorio.salvar(e);
                    return e;
                }
                boolean pivoConfirmado = false;
                if (passo.natureza() == Natureza.PIVO && falha instanceof FalhaTransitoria) {
                    // Timeout no pivô é falha ambígua: o crédito pode ter acontecido. Compensar às
                    // cegas estornaria a origem com o destino já creditado (dinheiro criado). O
                    // crédito não tem "desfazer", então a dúvida se resolve perguntando ao banco.
                    Optional<String> credito;
                    try {
                        credito = repetirAteDar(() -> bancos.consultar(e.pedido.bancoDestino(), e.chave("creditar")));
                    } catch (FalhaTransitoria semResposta) {
                        e.historico.add("crédito sem resposta e consulta fora do ar; será retomado");
                        repositorio.salvar(e);
                        return e;
                    }
                    if (credito.isPresent()) {
                        e.idCredito = credito.get();
                        e.historico.add("crédito sem resposta; a consulta pela chave confirmou " + e.idCredito);
                        pivoConfirmado = true; // o pivô passou: segue como um passo que deu certo
                    } else {
                        e.historico.add("crédito sem resposta; a consulta pela chave diz que não aconteceu");
                    }
                }
                if (!pivoConfirmado) {
                    // Antes do pivô (ou no pivô): desistir e desfazer. Grava COMPENSANDO antes de
                    // compensar, para que uma queda durante a compensação seja retomada compensando.
                    e.motivoDaFalha = passo.nome() + ": " + falha.getMessage();
                    e.status = Status.COMPENSANDO;
                    e.historico.add("falhou em " + passo.nome() + " -> compensando");
                    repositorio.salvar(e);
                    break;
                }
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

    /**
     * Tenta o passo algumas vezes, com backoff exponencial, enquanto a falha for transitória.
     * Uma {@code FalhaDefinitiva} não é capturada aqui: sobe na primeira vez, porque repetir
     * "saldo insuficiente" só gastaria tempo.
     */
    private void executarComRetry(Passo passo, Estado e) {
        FalhaTransitoria ultima = null;
        // Passos depois do pivô não têm a opção de desistir, então ganham mais tentativas antes
        // de a saga ser deixada EM_ANDAMENTO para uma retomada futura.
        int limite = passo.natureza() == Natureza.REPETIVEL ? tentativas * 2 : tentativas;
        for (int i = 0; i < limite; i++) {
            try {
                executar(passo.nome(), e);
                return;
            } catch (FalhaTransitoria t) {
                ultima = t;
                dormir(5L << i); // backoff exponencial curto: 5, 10, 20, 40 ms... (a demo não quer esperar)
            }
        }
        throw ultima;
    }

    /**
     * Executa um passo, passando a chave de idempotência do passo ({@code idDoPedido:passo}) e
     * guardando no estado o que a compensação vai precisar depois: o id da reserva (liberar
     * precisa dele) e a marca de que o débito foi tentado (o estorno usa a chave do débito).
     */
    private void executar(String passo, Estado e) {
        Pedido p = e.pedido;
        // switch com "->": cada caso é uma expressão ou bloco, sem "break" e sem cair no caso seguinte.
        switch (passo) {
            case "reservar" -> e.idReserva = risco.reservar(e.chave(passo), p.bancoOrigem(), p.contaOrigem(), p.centavos());
            // estornoPendente é marcado ANTES de chamar o banco: se a resposta se perder (timeout
            // com o débito feito), a compensação ainda sabe que precisa estornar, e estorna pela
            // chave do débito, sem precisar do id que não chegou.
            case "debitar" -> { e.estornoPendente = true; bancos.debitar(e.chave(passo), p.bancoOrigem(), p.contaOrigem(), p.centavos()); }
            case "creditar" -> e.idCredito = bancos.creditar(e.chave(passo), p.bancoDestino(), p.contaDestino(), p.centavos());
            case "lancar" -> ledger.lancar(e.chave(passo), p.bancoOrigem() + "/" + p.contaOrigem(), p.bancoDestino() + "/" + p.contaDestino(), p.centavos());
            // A reserva encerrada deixa de ser compensável: zerar o id impede que uma compensação
            // futura tente liberar de novo algo que já foi fechado.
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
            // O débito foi tentado: pode ter acontecido mesmo sem resposta. O estorno referencia o
            // débito pela chave dele; se o débito não existiu, o banco não faz nada e anula a chave.
            if (e.estornoPendente) {
                repetirAteDar(() -> bancos.estornar(e.chave("estornar"), e.pedido.bancoOrigem(), e.chave("debitar")));
                e.historico.add("compensado: estorno do débito " + e.chave("debitar"));
                e.estornoPendente = false; // zerado e gravado: uma retomada não estorna duas vezes
                repositorio.salvar(e);
            }
            // Um id preenchido quer dizer "a reserva está aberta e ainda não foi liberada".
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

    /**
     * Repete uma compensação enquanto a falha for transitória. Compensar não pode "desistir"
     * com facilidade (desistir aqui é deixar dinheiro fora do lugar), por isso o triplo de
     * tentativas. O teto no deslocamento ({@code Math.min(i, 6)}) limita a espera a 320 ms.
     */
    private void repetirAteDar(Runnable r) {
        repetirAteDar(() -> {
            r.run();
            return null;
        });
    }

    /** O mesmo, para uma operação que devolve um valor (a consulta pela chave). */
    private <T> T repetirAteDar(Supplier<T> operacao) {
        FalhaTransitoria ultima = null;
        for (int i = 0; i < tentativas * 3; i++) {
            try {
                return operacao.get();
            } catch (FalhaTransitoria t) {
                ultima = t;
                dormir(5L << Math.min(i, 6));
            }
        }
        throw ultima;
    }

    /** Espera sem propagar a interrupção como exceção, mas sem engoli-la (reacende a flag). */
    private static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

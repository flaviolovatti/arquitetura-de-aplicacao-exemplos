package exemplos.pagamentos.adaptadores;

import exemplos.pagamentos.aplicacao.Portas;
import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia;
import exemplos.pagamentos.aplicacao.Portas.ClienteDeRisco;
import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.Publicador;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.Portas.UnidadeDeTrabalho;
import exemplos.pagamentos.dominio.Modelos.DecisaoDeRisco;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Um "banco de dados" em memória com transação de verdade (commit/rollback), para que a demo
 * e os testes mostrem a outbox funcionando sem Postgres. Cada alteração feita dentro de uma
 * transação registra como se desfazer; se a transação lançar exceção, as alterações são
 * desfeitas na ordem inversa. É uma versão de brinquedo do que o banco faz com o log de undo.
 */
public final class EmMemoria implements UnidadeDeTrabalho {

    private final ReentrantLock trava = new ReentrantLock();
    private final ThreadLocal<Deque<Runnable>> desfazer = new ThreadLocal<>();
    private final Clock relogio;

    final Map<String, Pagamento> pagamentos = new LinkedHashMap<>();
    final Map<String, Long> versoes = new ConcurrentHashMap<>();
    final Map<String, Object[]> chaves = new ConcurrentHashMap<>(); // chave -> {hash, resposta|null, iniciadaEm}
    final Map<String, Evento> outbox = new LinkedHashMap<>();
    final Map<String, Boolean> publicados = new ConcurrentHashMap<>();

    /** Quanto tempo uma chave pode ficar "em andamento" antes de ser considerada abandonada. */
    public Duration prazoDeAndamento = Duration.ofSeconds(30);

    public EmMemoria(Clock relogio) {
        this.relogio = relogio;
    }

    @Override
    public <T> T executar(Supplier<T> trabalho) {
        trava.lock();
        desfazer.set(new ArrayDeque<>());
        try {
            T r = trabalho.get();
            return r; // commit: simplesmente não desfaz
        } catch (RuntimeException e) {
            desfazer.get().forEach(Runnable::run); // rollback, da última alteração para a primeira
            throw e;
        } finally {
            desfazer.remove();
            trava.unlock();
        }
    }

    private void aoDesfazer(Runnable r) {
        Deque<Runnable> d = desfazer.get();
        if (d != null) d.push(r);
    }

    // ------------------------------------------------------------------ repositório

    public final RepositorioDePagamentos repositorio = new RepositorioDePagamentos() {
        @Override
        public void inserir(Pagamento p) {
            p.versaoGravada(1);
            synchronized (pagamentos) {
                if (pagamentos.putIfAbsent(p.id(), copia(p)) != null) throw new IllegalStateException("id duplicado " + p.id());
            }
            versoes.put(p.id(), 1L);
            aoDesfazer(() -> { synchronized (pagamentos) { pagamentos.remove(p.id()); } versoes.remove(p.id()); });
        }

        @Override
        public void atualizar(Pagamento p) {
            // Equivalente a: UPDATE pagamento SET ..., versao = versao + 1 WHERE id = ? AND versao = ?
            long lida = p.versao();
            Long atual = versoes.get(p.id());
            if (atual == null || atual != lida || !versoes.replace(p.id(), lida, lida + 1)) {
                throw new Portas.ConflitoDeVersao(p.id());
            }
            p.versaoGravada(lida + 1);
            Pagamento antes;
            synchronized (pagamentos) { antes = pagamentos.put(p.id(), copia(p)); }
            aoDesfazer(() -> { synchronized (pagamentos) { pagamentos.put(p.id(), antes); } versoes.put(p.id(), lida); p.versaoGravada(lida); });
        }

        @Override
        public Optional<Pagamento> porId(String id) {
            synchronized (pagamentos) {
                return Optional.ofNullable(pagamentos.get(id)).map(EmMemoria::copia);
            }
        }

        @Override
        public Optional<Pagamento> porReferencia(String referencia) {
            synchronized (pagamentos) {
                return pagamentos.values().stream().filter(x -> x.referencia().equals(referencia)).findFirst().map(EmMemoria::copia);
            }
        }

        @Override
        public List<Pagamento> todos() {
            synchronized (pagamentos) {
                return pagamentos.values().stream().map(EmMemoria::copia).toList();
            }
        }
    };

    private static Pagamento copia(Pagamento p) {
        return Pagamento.reconstituir(p.id(), p.banco(), p.conta(), p.valorCentavos(), p.destino(), p.referencia(),
                p.criadoEm(), p.status(), p.idReservaNoRisco(), p.motivo(), p.versao());
    }

    // ------------------------------------------------------------------ idempotência

    public final ArmazemDeIdempotencia idempotencia = new ArmazemDeIdempotencia() {
        @Override
        public Situacao iniciar(String chave, String hash) {
            Instant agora = relogio.instant();
            Object[] novo = {hash, null, agora};
            // putIfAbsent é o "INSERT ... ON CONFLICT DO NOTHING": só um pedido ganha a chave.
            Object[] existente = chaves.putIfAbsent(chave, novo);
            if (existente == null) return new Situacao.Nova();
            if (!existente[0].equals(hash)) return new Situacao.CorpoDiferente();
            if (existente[1] != null) return new Situacao.Concluida((Resposta) existente[1]);
            // Em andamento há tempo demais: o processo que pegou a chave provavelmente morreu.
            if (Duration.between((Instant) existente[2], agora).compareTo(prazoDeAndamento) > 0
                    && chaves.replace(chave, existente, novo)) {
                return new Situacao.Nova();
            }
            return new Situacao.EmAndamento();
        }

        @Override
        public void concluir(String chave, Resposta resposta) {
            Object[] antes = chaves.get(chave);
            chaves.put(chave, new Object[]{antes[0], resposta, antes[2]});
            aoDesfazer(() -> chaves.put(chave, antes));
        }

        @Override
        public void liberar(String chave) {
            chaves.computeIfPresent(chave, (k, v) -> v[1] == null ? null : v);
        }
    };

    // ------------------------------------------------------------------ outbox

    public final Outbox outboxPorta = new Outbox() {
        @Override
        public void guardar(Evento e) {
            synchronized (outbox) { outbox.put(e.id(), e); }
            aoDesfazer(() -> { synchronized (outbox) { outbox.remove(e.id()); } });
        }

        @Override
        public List<Evento> pendentes(int limite) {
            synchronized (outbox) {
                return outbox.values().stream().filter(e -> !publicados.containsKey(e.id())).limit(limite).toList();
            }
        }

        @Override
        public void marcarPublicado(String idEvento) {
            publicados.put(idEvento, true);
        }
    };

    // ------------------------------------------------------------------ broker e risco falsos

    /** Broker em memória. {@code falhar} simula o broker fora do ar. */
    public static final class Broker implements Publicador {
        public final List<Evento> recebidos = new CopyOnWriteArrayList<>();
        public volatile boolean falhar;

        @Override
        public void publicar(Evento e) {
            if (falhar) throw new IllegalStateException("broker indisponível");
            recebidos.add(e);
        }
    }

    /**
     * Risk Engine falsa: aprova até um limite e conta quantas decisões distintas recebeu.
     * Também encerra reservas; {@code falharAoEncerrar} simula a Risk Engine fora do ar nessa hora.
     */
    public static final class RiscoFalso implements ClienteDeRisco, EncerradorDeReserva {
        public final long limite;
        public final Map<String, String> reservas = new ConcurrentHashMap<>();
        /** Latência simulada da chamada à Risk Engine. */
        public volatile long latenciaMs;
        /** Reservas encerradas, sem repetição: encerrar de novo não muda nada, como na Risk Engine. */
        public final Set<String> encerradas = ConcurrentHashMap.newKeySet();
        /** Quantas vezes alguém pediu para encerrar, contando as repetições. */
        public final AtomicInteger pedidosDeEncerrar = new AtomicInteger();
        public volatile boolean falharAoEncerrar;

        public RiscoFalso(long limite) {
            this.limite = limite;
        }

        @Override
        public DecisaoDeRisco decidir(String idTransacao, String banco, String conta, long valor, String destino) {
            if (latenciaMs > 0) {
                try { Thread.sleep(latenciaMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (valor > limite) return new DecisaoDeRisco.Negada("LIMITE_POR_TRANSACAO");
            // Idempotente como a Risk Engine de verdade: mesma transação, mesma reserva.
            return new DecisaoDeRisco.Aprovada(reservas.computeIfAbsent(idTransacao, k -> "rsv-" + reservas.size()));
        }

        @Override
        public void encerrar(String idReserva) {
            if (falharAoEncerrar) throw new IllegalStateException("Risk Engine indisponível");
            pedidosDeEncerrar.incrementAndGet();
            encerradas.add(idReserva);
        }

        /** Reservas aprovadas e ainda não encerradas: é o valor que a Risk Engine desconta do saldo. */
        public long abertas() {
            return reservas.values().stream().filter(r -> !encerradas.contains(r)).count();
        }
    }

    /** Lista de eventos que estão na outbox (para a demo). */
    public List<Evento> eventosNaOutbox() {
        synchronized (outbox) {
            return new ArrayList<>(outbox.values());
        }
    }
}

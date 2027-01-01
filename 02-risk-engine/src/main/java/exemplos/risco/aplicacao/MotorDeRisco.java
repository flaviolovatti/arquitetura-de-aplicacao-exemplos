package exemplos.risco.aplicacao;

import exemplos.risco.aplicacao.Portas.ArmazemDeSaldos;
import exemplos.risco.aplicacao.Portas.Auditoria;
import exemplos.risco.aplicacao.Portas.LeitorDeSaldo;
import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Politica;
import exemplos.risco.dominio.Regra;
import exemplos.risco.dominio.Tipos;
import exemplos.risco.dominio.Tipos.Motivo;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;
import exemplos.risco.dominio.Tipos.RegistroDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * O caso de uso central: decidir se uma conta pode gastar um valor agora.
 *
 * <p>Passos, na ordem:
 * <ol>
 *   <li>idempotência: a mesma transação sempre recebe a mesma decisão;</li>
 *   <li>frescor: se o saldo guardado é velho, tenta ler de novo, dentro de um orçamento de tempo;</li>
 *   <li>sem dado confiável, aplica o modo de falha da política (fechada, aberta ou revisão);</li>
 *   <li>avalia as regras (limite, velocidade, frescor...), guardando o motivo de cada uma;</li>
 *   <li>se tudo passou, reserva o saldo de forma atômica (é aqui que o gasto duplo morre);</li>
 *   <li>avalia a política desafiante em modo sombra (shadow), sem efeito, e audita tudo.</li>
 * </ol>
 */
public final class MotorDeRisco implements AvaliadorDeRisco {

    private final Politica politica;
    private final Politica desafiante; // pode ser null
    private final ArmazemDeSaldos armazem;
    private final LeitorDeSaldo leitor;
    private final Reservas reservas;
    private final Auditoria auditoria;
    private final Clock relogio;
    private final Map<String, CompletableFuture<Decisao>> decididas = new ConcurrentHashMap<>();
    private final Map<String, Deque<Instant>> tentativasPorConta = new ConcurrentHashMap<>();

    public MotorDeRisco(Politica politica, Politica desafiante, ArmazemDeSaldos armazem, LeitorDeSaldo leitor,
                        Reservas reservas, Auditoria auditoria, Clock relogio) {
        this.politica = politica;
        this.desafiante = desafiante;
        this.armazem = armazem;
        this.leitor = leitor;
        this.reservas = reservas;
        this.auditoria = auditoria;
        this.relogio = relogio;
    }

    // <regiao idempotencia-da-decisao>
    @Override
    public Decisao decidir(PedidoDeDecisao pedido) {
        // "Single flight": a primeira chamada com este idTransacao registra um futuro e calcula;
        // chamadas simultâneas com o mesmo id esperam o mesmo futuro. Nenhuma reserva em dobro,
        // mesmo se a API de pagamentos repetir a chamada por timeout.
        CompletableFuture<Decisao> meu = new CompletableFuture<>();
        CompletableFuture<Decisao> existente = decididas.putIfAbsent(pedido.idTransacao(), meu);
        if (existente != null) {
            return existente.join();
        }
        try {
            Decisao d = calcular(pedido);
            meu.complete(d);
            return d;
        } catch (RuntimeException e) {
            decididas.remove(pedido.idTransacao()); // erro inesperado: deixa tentar de novo
            meu.completeExceptionally(e);
            throw e;
        }
    }
    // </regiao idempotencia-da-decisao>

    private Decisao calcular(PedidoDeDecisao pedido) {
        long inicio = System.nanoTime();
        Instant agora = relogio.instant();
        Optional<SnapshotDeSaldo> snapshot = snapshotConfiavel(pedido, agora);
        int naJanela = contarTentativas(pedido.chaveDaConta(), agora);

        // A sombra é avaliada ANTES da principal, para não enxergar a reserva que a principal
        // está prestes a criar para esta mesma transação.
        Decisao sombra = desafiante == null ? null : snapshot
                .map(s -> avaliar(desafiante, pedido, s, agora, naJanela, false))
                .orElseGet(() -> semDado(desafiante, pedido));
        Decisao decisao = snapshot
                .map(s -> avaliar(politica, pedido, s, agora, naJanela, true))
                .orElseGet(() -> semDado(politica, pedido));

        auditoria.registrar(new RegistroDeDecisao(pedido, decisao, politica.versao(), agora,
                snapshot.map(SnapshotDeSaldo::lidoEm).orElse(null),
                snapshot.map(SnapshotDeSaldo::disponivelCentavos).orElse(0L),
                sombra, (System.nanoTime() - inicio) / 1_000));
        return decisao;
    }

    // <regiao frescor>
    /**
     * Usa o snapshot ingerido se ele for recente. Se for velho (ou não existir), pede uma
     * leitura nova ao conector, mas só espera o orçamento da política. Passou disso, segue
     * com o que tem: é melhor decidir com um dado de 5 minutos atrás (e dizer isso no motivo)
     * do que deixar o pagamento do cliente esperando um banco lento.
     */
    private Optional<SnapshotDeSaldo> snapshotConfiavel(PedidoDeDecisao p, Instant agora) {
        Optional<SnapshotDeSaldo> guardado = armazem.ultimo(p.banco(), p.conta());
        boolean velho = guardado.map(s -> Duration.between(s.lidoEm(), agora).compareTo(politica.idadeParaReler()) > 0).orElse(true);
        if (!velho) {
            return guardado;
        }
        Optional<SnapshotDeSaldo> novo = leitor.lerAgora(p.banco(), p.conta(), politica.orcamentoDeLeitura());
        novo.ifPresent(armazem::aceitar);
        return novo.isPresent() ? novo : guardado;
    }
    // </regiao frescor>

    private Decisao avaliar(Politica pol, PedidoDeDecisao pedido, SnapshotDeSaldo snapshot, Instant agora,
                            int naJanela, boolean comEfeito) {
        var ctx = new Regra.Contexto(pedido, snapshot, agora, naJanela);
        List<Motivo> reprovacoes = new ArrayList<>();
        List<Motivo> duvidas = new ArrayList<>();
        for (Regra regra : pol.regras()) {
            // Pattern matching sobre o resultado selado: o compilador garante os três casos.
            switch (regra.avaliar(ctx)) {
                case Regra.Resultado.Passou p -> { }
                case Regra.Resultado.Reprovou r -> reprovacoes.add(r.motivo());
                case Regra.Resultado.Duvida d -> duvidas.add(d.motivo());
            }
        }
        if (!reprovacoes.isEmpty()) {
            return new Decisao.Negada(pedido.idTransacao(), List.copyOf(reprovacoes));
        }
        if (!duvidas.isEmpty()) {
            return new Decisao.EmRevisao(pedido.idTransacao(), List.copyOf(duvidas));
        }
        return checarSaldo(pedido, snapshot, comEfeito);
    }

    // <regiao checar-saldo>
    private Decisao checarSaldo(PedidoDeDecisao pedido, SnapshotDeSaldo snapshot, boolean comEfeito) {
        long comprometido = reservas.comprometido(pedido.chaveDaConta());
        if (!comEfeito) {
            // Modo sombra: só calcula, não reserva nada.
            return snapshot.disponivelCentavos() - comprometido >= pedido.valorCentavos()
                    ? new Decisao.Aprovada(pedido.idTransacao(), null, List.of())
                    : new Decisao.Negada(pedido.idTransacao(), List.of(new Motivo("SALDO_INSUFICIENTE", "sombra")));
        }
        return reservas.reservarSeCouber(pedido.chaveDaConta(), pedido.idTransacao(), pedido.valorCentavos(), snapshot.disponivelCentavos())
                .<Decisao>map(r -> new Decisao.Aprovada(pedido.idTransacao(), r.id(), List.of(Motivo.de("SALDO_OK",
                        "disponível %s, já comprometido %s", Tipos.reais(snapshot.disponivelCentavos()), Tipos.reais(comprometido)))))
                .orElseGet(() -> new Decisao.Negada(pedido.idTransacao(), List.of(Motivo.de("SALDO_INSUFICIENTE",
                        "pedido %s, disponível %s, já comprometido %s", Tipos.reais(pedido.valorCentavos()),
                        Tipos.reais(snapshot.disponivelCentavos()), Tipos.reais(reservas.comprometido(pedido.chaveDaConta()))))));
    }
    // </regiao checar-saldo>

    private Decisao semDado(Politica pol, PedidoDeDecisao pedido) {
        var motivo = new Motivo("SEM_DADO", "nenhum saldo confiável e a leitura no banco não respondeu a tempo");
        return switch (pol.semDadoConfiavel()) {
            case FECHADA -> new Decisao.Negada(pedido.idTransacao(), List.of(motivo));
            case ABERTA -> new Decisao.Aprovada(pedido.idTransacao(), null, List.of(motivo));
            case REVISAO -> new Decisao.EmRevisao(pedido.idTransacao(), List.of(motivo));
        };
    }

    /** Conta as tentativas da conta na janela da regra de velocidade (e registra esta). */
    private int contarTentativas(String conta, Instant agora) {
        Duration janela = politica.regras().stream()
                .filter(r -> r instanceof Regra.Velocidade).map(r -> ((Regra.Velocidade) r).janela())
                .findFirst().orElse(Duration.ofMinutes(1));
        int[] antes = new int[1];
        tentativasPorConta.compute(conta, (k, fila) -> {
            Deque<Instant> f = fila == null ? new ArrayDeque<>() : fila;
            while (!f.isEmpty() && f.peekFirst().isBefore(agora.minus(janela))) f.pollFirst();
            antes[0] = f.size();
            f.addLast(agora);
            return f;
        });
        return antes[0];
    }

    /** Encerra a reserva de uma transação aprovada (liquidou ou falhou). */
    public boolean encerrarReserva(String idReserva) {
        return reservas.encerrar(idReserva);
    }
}

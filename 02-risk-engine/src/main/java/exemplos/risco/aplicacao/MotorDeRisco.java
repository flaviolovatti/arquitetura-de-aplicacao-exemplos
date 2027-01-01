// Papel no exemplo: o caso de uso central, a versão "depois". Recebe um PedidoDeDecisao (da
// API HTTP, da demo ou dos testes, pela porta AvaliadorDeRisco), busca o saldo pelas portas
// ArmazemDeSaldos e LeitorDeSaldo, aplica as regras da Politica (dominio/), reserva o saldo em
// Reservas e registra tudo na Auditoria. É o único lugar que conhece a ordem dos passos.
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
 *
 * <p>Thread safety: {@code decidir} é chamado ao mesmo tempo por muitas virtual threads (uma
 * por requisição HTTP). Todo estado mutável fica em {@code ConcurrentHashMap} e é alterado só
 * dentro de {@code compute}/{@code putIfAbsent}, que são atômicos por chave.
 */
public final class MotorDeRisco implements AvaliadorDeRisco {

    private final Politica politica;
    private final Politica desafiante; // pode ser null (sem modo sombra)
    private final ArmazemDeSaldos armazem;
    private final LeitorDeSaldo leitor;
    private final Reservas reservas;
    private final Auditoria auditoria;
    private final Clock relogio;
    // idTransacao -> decisão (ou a promessa dela, enquanto é calculada). CompletableFuture é um
    // valor que ficará pronto depois: quem chama join() espera até alguém chamar complete().
    // Nunca é limpo: em produção isto seria uma tabela com prazo de retenção (ver Limites na página).
    private final Map<String, CompletableFuture<Decisao>> decididas = new ConcurrentHashMap<>();
    // "banco/conta" -> instantes das tentativas recentes, para a regra de velocidade.
    private final Map<String, Deque<Instant>> tentativasPorConta = new ConcurrentHashMap<>();

    /**
     * Recebe todas as dependências prontas (injeção pelo construtor): quem monta é o
     * RiskEngineApp, a demo ou o teste. O {@code Clock} também vem de fora para que os testes
     * controlem o tempo sem {@code Thread.sleep}.
     */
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
        // putIfAbsent é atômico: de N chamadas simultâneas, exatamente uma vê null e calcula.
        CompletableFuture<Decisao> existente = decididas.putIfAbsent(pedido.idTransacao(), meu);
        if (existente != null) {
            return existente.join(); // espera a primeira terminar (ou devolve na hora, se já terminou)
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

    /**
     * O cálculo de fato, sem idempotência (quem garante que roda uma vez por transação é o
     * {@code decidir}). A ordem importa: saldo, contagem de velocidade, sombra, principal,
     * auditoria.
     */
    private Decisao calcular(PedidoDeDecisao pedido) {
        long inicio = System.nanoTime();
        Instant agora = relogio.instant();
        Optional<SnapshotDeSaldo> snapshot = snapshotConfiavel(pedido, agora);
        // Conta e registra esta tentativa antes das regras: tentativas negadas também contam,
        // que é justamente o que pega um robô testando valores.
        int naJanela = contarTentativas(pedido.chaveDaConta(), agora);

        // A sombra é avaliada ANTES da principal, para não enxergar a reserva que a principal
        // está prestes a criar para esta mesma transação. Ela usa o mesmo snapshot e a mesma
        // contagem da principal: compara só as regras e o modo de falha, não a idade para reler.
        // Optional.map aplica a função se houver snapshot; orElseGet diz o que fazer se não houver.
        Decisao sombra = desafiante == null ? null : snapshot
                .map(s -> avaliar(desafiante, pedido, s, agora, naJanela, false))
                .orElseGet(() -> semDado(desafiante, pedido));
        Decisao decisao = snapshot
                .map(s -> avaliar(politica, pedido, s, agora, naJanela, true))
                .orElseGet(() -> semDado(politica, pedido));

        // Audita depois de decidir e antes de responder. Com armazenamento durável, reserva e
        // registro iriam na mesma transação: senão, uma queda entre os dois deixa uma reserva
        // sem auditoria.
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
        // Sem snapshot nenhum, orElse(true): "não ter" conta como "velho" e também dispara a leitura.
        boolean velho = guardado.map(s -> Duration.between(s.lidoEm(), agora).compareTo(politica.idadeParaReler()) > 0).orElse(true);
        if (!velho) {
            return guardado;
        }
        Optional<SnapshotDeSaldo> novo = leitor.lerAgora(p.banco(), p.conta(), politica.orcamentoDeLeitura());
        novo.ifPresent(armazem::aceitar); // a leitura nova também atualiza o armazém, para os próximos pedidos
        return novo.isPresent() ? novo : guardado; // leitura falhou: fica o velho (a regra DadoFresco julga se ainda serve)
    }
    // </regiao frescor>

    /**
     * Roda todas as regras da política e junta os resultados: qualquer reprovação nega; senão,
     * qualquer dúvida manda para revisão; senão, a última palavra é do saldo. Todas rodam (não
     * para na primeira) para que a decisão traga todos os motivos de uma vez.
     *
     * @param comEfeito {@code false} na sombra: calcula sem reservar nada
     */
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
        // Este "comprometido" serve só para a sombra e para o texto do motivo. A checagem que
        // vale é a de dentro de reservarSeCouber, atômica com a reserva.
        long comprometido = reservas.comprometido(pedido.chaveDaConta());
        if (!comEfeito) {
            // Modo sombra: só calcula, não reserva nada.
            return snapshot.disponivelCentavos() - comprometido >= pedido.valorCentavos()
                    ? new Decisao.Aprovada(pedido.idTransacao(), null, List.of())
                    : new Decisao.Negada(pedido.idTransacao(), List.of(new Motivo("SALDO_INSUFICIENTE", "sombra")));
        }
        // .<Decisao>map: diz ao compilador que o Optional resultante é de Decisao (e não de
        // Aprovada), para que o orElseGet possa devolver uma Negada.
        return reservas.reservarSeCouber(pedido.chaveDaConta(), pedido.idTransacao(), pedido.valorCentavos(), snapshot.disponivelCentavos())
                .<Decisao>map(r -> new Decisao.Aprovada(pedido.idTransacao(), r.id(), List.of(Motivo.de("SALDO_OK",
                        "disponível %s, já comprometido %s", Tipos.reais(snapshot.disponivelCentavos()), Tipos.reais(comprometido)))))
                .orElseGet(() -> new Decisao.Negada(pedido.idTransacao(), List.of(Motivo.de("SALDO_INSUFICIENTE",
                        "pedido %s, disponível %s, já comprometido %s", Tipos.reais(pedido.valorCentavos()),
                        Tipos.reais(snapshot.disponivelCentavos()), Tipos.reais(reservas.comprometido(pedido.chaveDaConta()))))));
    }
    // </regiao checar-saldo>

    /**
     * Sem nenhum saldo em que se apoiar, a política decide pelo modo de falha. Note que ABERTA
     * aprova sem reserva: não há saldo conhecido para descontar, e o risco é aceito de olhos abertos.
     */
    private Decisao semDado(Politica pol, PedidoDeDecisao pedido) {
        var motivo = new Motivo("SEM_DADO", "nenhum saldo confiável e a leitura no banco não respondeu a tempo");
        // switch sobre enum como expressão: sem default, o compilador exige os três valores.
        return switch (pol.semDadoConfiavel()) {
            case FECHADA -> new Decisao.Negada(pedido.idTransacao(), List.of(motivo));
            case ABERTA -> new Decisao.Aprovada(pedido.idTransacao(), null, List.of(motivo));
            case REVISAO -> new Decisao.EmRevisao(pedido.idTransacao(), List.of(motivo));
        };
    }

    /**
     * Conta as tentativas da conta na janela da regra de velocidade (e registra esta). Janela
     * deslizante: antes de contar, tira da fila os instantes mais velhos que a janela. Devolve
     * quantas havia ANTES desta. Se a política não tem regra de velocidade, usa 1 min só para
     * manter a fila pequena.
     */
    private int contarTentativas(String conta, Instant agora) {
        Duration janela = politica.regras().stream()
                .filter(r -> r instanceof Regra.Velocidade).map(r -> ((Regra.Velocidade) r).janela())
                .findFirst().orElse(Duration.ofMinutes(1));
        // Array de uma posição: uma lambda só pode usar variáveis locais "efetivamente finais",
        // então o resultado sai por dentro do array.
        int[] antes = new int[1];
        // Dentro do compute, a fila da conta só é tocada por uma thread por vez (ArrayDeque não é thread-safe).
        tentativasPorConta.compute(conta, (k, fila) -> {
            Deque<Instant> f = fila == null ? new ArrayDeque<>() : fila;
            while (!f.isEmpty() && f.peekFirst().isBefore(agora.minus(janela))) f.pollFirst();
            antes[0] = f.size();
            f.addLast(agora);
            return f;
        });
        return antes[0];
    }

    /**
     * Encerra a reserva de uma transação aprovada (liquidou ou falhou). Chamado pela rota
     * {@code POST /v1/reservas/{id}/encerrar}, que a API de pagamentos usa depois de gravar o
     * resultado do banco. {@code false} quando a reserva não existe (ou já foi encerrada).
     */
    public boolean encerrarReserva(String idReserva) {
        return reservas.encerrar(idReserva);
    }
}

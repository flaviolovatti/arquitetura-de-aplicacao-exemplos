package exemplos.pagamentos.aplicacao;

import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia;
import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia.Situacao;
import exemplos.pagamentos.aplicacao.Portas.ClienteDeRisco;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.Portas.UnidadeDeTrabalho;
import exemplos.pagamentos.dominio.Modelos.DecisaoDeRisco;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;

/**
 * Caso de uso: criar um pagamento com idempotência e outbox.
 *
 * <p>Três garantias, cada uma com a sua técnica:
 * <ul>
 *   <li><b>o cliente pode repetir à vontade</b>: chave de idempotência com hash do pedido;</li>
 *   <li><b>o pagamento e o evento nascem juntos ou não nascem</b>: outbox na mesma transação;</li>
 *   <li><b>nenhuma chamada remota dentro da transação</b>: a Risk Engine é chamada antes, e é
 *       idempotente pelo id da transação, que aqui é derivado da chave.</li>
 * </ul>
 */
public final class CriarPagamento {

    private final ArmazemDeIdempotencia idempotencia;
    private final RepositorioDePagamentos repositorio;
    private final Outbox outbox;
    private final UnidadeDeTrabalho transacao;
    private final ClienteDeRisco risco;
    private final Clock relogio;

    public CriarPagamento(ArmazemDeIdempotencia idempotencia, RepositorioDePagamentos repositorio, Outbox outbox,
                          UnidadeDeTrabalho transacao, ClienteDeRisco risco, Clock relogio) {
        this.idempotencia = idempotencia;
        this.repositorio = repositorio;
        this.outbox = outbox;
        this.transacao = transacao;
        this.risco = risco;
        this.relogio = relogio;
    }

    // <regiao criar-pagamento>
    public Resposta executar(String chaveDeIdempotencia, PedidoDePagamento pedido) {
        if (chaveDeIdempotencia == null || chaveDeIdempotencia.isBlank()) {
            return new Resposta(400, null, null, "cabeçalho Idempotency-Key é obrigatório");
        }
        switch (idempotencia.iniciar(chaveDeIdempotencia, hash(pedido))) {
            case Situacao.Concluida c -> { return c.resposta(); }          // repetição: mesma resposta
            case Situacao.EmAndamento e -> { return new Resposta(409, null, null, "pedido com esta chave ainda em processamento"); }
            case Situacao.CorpoDiferente d -> { return new Resposta(422, null, null, "chave de idempotência já usada com outro pedido"); }
            case Situacao.Nova n -> { }
        }
        try {
            // O id é derivado da chave: se esta execução morrer no meio e o cliente repetir,
            // a nova execução pede à Risk Engine a decisão da MESMA transação, e a Risk Engine
            // (que também é idempotente) devolve a mesma reserva em vez de criar outra.
            String id = "pg-" + hash(chaveDeIdempotencia).substring(0, 16);
            DecisaoDeRisco decisao = risco.decidir(id, pedido.banco(), pedido.conta(), pedido.valorCentavos(), pedido.destino());

            return transacao.executar(() -> {
                var p = new Pagamento(id, pedido.banco(), pedido.conta(), pedido.valorCentavos(), pedido.destino(),
                        "E2E" + id.substring(3).toUpperCase(), relogio.instant());
                String tipoDeEvento = switch (decisao) {
                    case DecisaoDeRisco.Aprovada a -> { p.aprovar(a.idReserva()); yield "PagamentoAprovado"; }
                    case DecisaoDeRisco.Negada n -> { p.negar(n.motivo()); yield "PagamentoNegado"; }
                    case DecisaoDeRisco.EmRevisao r -> { p.mandarParaRevisao(r.motivo()); yield "PagamentoEmRevisao"; }
                };
                repositorio.inserir(p);
                outbox.guardar(evento(tipoDeEvento, p));          // mesma transação do INSERT
                var resposta = new Resposta(201, p.id(), p.status().name(), p.motivo());
                idempotencia.concluir(chaveDeIdempotencia, resposta); // também na mesma transação
                return resposta;
            });
        } catch (RuntimeException e) {
            idempotencia.liberar(chaveDeIdempotencia); // nada foi gravado: o cliente pode tentar de novo
            throw e;
        }
    }
    // </regiao criar-pagamento>

    private Evento evento(String tipo, Pagamento p) {
        return new Evento(tipo + ":" + p.id(), tipo, p.id(), Map.of(
                "banco", p.banco(), "conta", p.conta(), "valor_centavos", p.valorCentavos(),
                "destino", p.destino(), "referencia", p.referencia(), "status", p.status().name()), relogio.instant());
    }

    static String hash(PedidoDePagamento p) {
        return hash(p.banco() + "|" + p.conta() + "|" + p.valorCentavos() + "|" + p.destino());
    }

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

// Papel no exemplo: o caso de uso principal, a versão "depois" de CriarPagamentoIngenuo. Usa as
// portas de Portas.java; é chamado pelo PagamentoController (app-spring), pela demo e pelos testes.
// O evento que ele grava na outbox é publicado mais tarde pelo RelayDoOutbox.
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
 *
 * <p>A ordem das etapas é a lição: (1) reservar a chave, (2) perguntar à Risk Engine, fora de
 * qualquer transação, (3) numa transação só, gravar pagamento, evento e resposta da chave.
 * Se a (3) falhar, nada foi gravado e a chave é liberada para o cliente tentar de novo.
 */
public final class CriarPagamento {

    private final ArmazemDeIdempotencia idempotencia;
    private final RepositorioDePagamentos repositorio;
    private final Outbox outbox;
    private final UnidadeDeTrabalho transacao;
    private final ClienteDeRisco risco;
    private final Clock relogio;

    /** Recebe as portas prontas: quem monta é a Composicao (app-spring) ou a demo. */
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
    // Devolve sempre uma Resposta (201, 400, 409, 422). Só lança exceção quando algo falhou de
    // verdade (Risk Engine fora, banco de dados fora): no app-spring, o Spring responde 500.
    // O switch abaixo é "switch com padrões": cada case testa o tipo e já dá nome à variável.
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
            String id = "pg-" + hash(chaveDeIdempotencia).substring(0, 16); // 16 hexa = 64 bits: colisão improvável
            DecisaoDeRisco decisao = risco.decidir(id, pedido.banco(), pedido.conta(), pedido.valorCentavos(), pedido.destino());

            // Daqui para baixo, só escritas locais: nenhuma chamada de rede segura a transação aberta.
            return transacao.executar(() -> {
                var p = new Pagamento(id, pedido.banco(), pedido.conta(), pedido.valorCentavos(), pedido.destino(),
                        "E2E" + id.substring(3).toUpperCase(), relogio.instant()); // EndToEndId: viaja até o banco e volta no webhook
                // switch como expressão sobre um tipo sealed: sem default, e yield devolve o valor de cada ramo.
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
            // Nada foi gravado aqui: liberar a chave deixa o cliente tentar de novo. Se a Risk Engine
            // chegou a reservar e o cliente nunca repetir, a reserva fica aberta (limite do exemplo).
            idempotencia.liberar(chaveDeIdempotencia); // nada foi gravado: o cliente pode tentar de novo
            throw e;
        }
    }
    // </regiao criar-pagamento>

    /** O evento da outbox. O id "tipo:pagamento" é estável: se alguém gravasse de novo, seria a mesma chave única. */
    private Evento evento(String tipo, Pagamento p) {
        return new Evento(tipo + ":" + p.id(), tipo, p.id(), Map.of(
                "banco", p.banco(), "conta", p.conta(), "valor_centavos", p.valorCentavos(),
                "destino", p.destino(), "referencia", p.referencia(), "status", p.status().name()), relogio.instant());
    }

    /**
     * Impressão digital do pedido, guardada junto da chave para detectar "mesma chave, outro
     * corpo" (422). O "|" separa os campos para "ab"+"c" não dar o mesmo hash que "a"+"bc".
     */
    static String hash(PedidoDePagamento p) {
        return hash(p.banco() + "|" + p.conta() + "|" + p.valorCentavos() + "|" + p.destino());
    }

    /** SHA-256 em hexadecimal (64 caracteres, o tamanho da coluna hash_pedido). */
    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // todo JDK traz SHA-256: não acontece na prática
        }
    }
}

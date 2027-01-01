// Papel no exemplo: o "antes". Só a demo usa (cenários 1 e 4), para mostrar os dois defeitos
// lado a lado com CriarPagamento, o "depois". Nunca use este código como modelo.
package exemplos.pagamentos.aplicacao;

import exemplos.pagamentos.aplicacao.Portas.Publicador;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

// <regiao ingenuo>
/**
 * A versão "antes", com os dois defeitos mais comuns em APIs de pagamento:
 * <ol>
 *   <li>sem idempotência: cada repetição do cliente (timeout, clique duplo, retry do app) cria
 *       outro pagamento;</li>
 *   <li>escrita dupla (dual write): grava no banco e depois publica no broker, como duas
 *       operações independentes. Se o processo cair entre as duas, o pagamento existe e
 *       ninguém fica sabendo: a saga não envia, o ledger não lança.</li>
 * </ol>
 */
public final class CriarPagamentoIngenuo {

    private final RepositorioDePagamentos repositorio;
    private final Publicador publicador;
    private final Clock relogio;
    /**
     * Para a demo: simula o processo morrendo entre o INSERT e o publish. {@code volatile}: a
     * escrita feita por uma thread fica visível para as outras na hora, sem cache.
     */
    public volatile boolean cairDepoisDeGravar;

    public CriarPagamentoIngenuo(RepositorioDePagamentos repositorio, Publicador publicador, Clock relogio) {
        this.repositorio = repositorio;
        this.publicador = publicador;
        this.relogio = relogio;
    }

    /** Cria, grava e publica. Sem chave: duas chamadas iguais são dois pagamentos. */
    public Resposta executar(PedidoDePagamento pedido) {
        String id = "pg-" + UUID.randomUUID().toString().substring(0, 8); // id aleatório: cada repetição ganha um novo
        var p = new Pagamento(id, pedido.banco(), pedido.conta(), pedido.valorCentavos(), pedido.destino(), "E2E" + id, relogio.instant());
        p.aprovar(null);                                         // nem pergunta à Risk Engine: não é o foco aqui
        repositorio.inserir(p);                                  // 1. grava (commit): o pagamento já existe
        if (cairDepoisDeGravar) throw new IllegalStateException("processo caiu"); // a janela da escrita dupla
        publicador.publicar(new Evento("PagamentoAprovado:" + id, "PagamentoAprovado", id, Map.of(), relogio.instant())); // 2. publica
        return new Resposta(201, id, p.status().name(), null);
    }
}
// </regiao ingenuo>

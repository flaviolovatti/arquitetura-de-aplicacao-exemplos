package exemplos.pagamentos.spring.api;

import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/**
 * Adaptador HTTP de entrada. Só traduz: HTTP para comando, resposta do caso de uso para HTTP.
 *
 * <pre>
 * curl -X POST localhost:8084/v1/pagamentos -H 'Idempotency-Key: 7f9c...' -H 'Content-Type: application/json' \
 *      -d '{"banco":"aurora","conta":"ana-001","valor_centavos":12000,"destino":"loja"}'
 * </pre>
 */
@RestController
@RequestMapping("/v1/pagamentos")
public class PagamentoController {

    /** Corpo do POST. Nomes em snake_case para casar com os outros serviços do repositório. */
    public record PedidoJson(String banco, String conta, Long valor_centavos, String destino) {}

    /** Representação pública do pagamento: o modelo de domínio nunca sai cru pela API (DTO, exemplo 02 do caderno). */
    public record PagamentoJson(String id, String banco, String conta, long valor_centavos, String destino,
                                String referencia, String status, String motivo) {
        static PagamentoJson de(Pagamento p) {
            return new PagamentoJson(p.id(), p.banco(), p.conta(), p.valorCentavos(), p.destino(), p.referencia(),
                    p.status().name(), p.motivo());
        }
    }

    private final CriarPagamento criarPagamento;
    private final RepositorioDePagamentos repositorio;

    public PagamentoController(CriarPagamento criarPagamento, RepositorioDePagamentos repositorio) {
        this.criarPagamento = criarPagamento;
        this.repositorio = repositorio;
    }

    @PostMapping
    public ResponseEntity<?> criar(@RequestHeader(value = "Idempotency-Key", required = false) String chave,
                                   @RequestBody PedidoJson corpo) {
        if (corpo.banco() == null || corpo.conta() == null || corpo.valor_centavos() == null || corpo.valor_centavos() <= 0) {
            return problema(HttpStatus.BAD_REQUEST, "pedido-invalido", "banco, conta e valor_centavos > 0 são obrigatórios");
        }
        Resposta r = criarPagamento.executar(chave,
                new PedidoDePagamento(corpo.banco(), corpo.conta(), corpo.valor_centavos(), corpo.destino() == null ? "" : corpo.destino()));
        if (r.status() >= 400) {
            String tipo = switch (r.status()) {
                case 409 -> "em-processamento";
                case 422 -> "chave-reutilizada";
                default -> "pedido-invalido";
            };
            return problema(HttpStatus.valueOf(r.status()), tipo, r.detalhe());
        }
        return repositorio.porId(r.pagamentoId())
                .<ResponseEntity<?>>map(p -> ResponseEntity.created(URI.create("/v1/pagamentos/" + p.id())).body(PagamentoJson.de(p)))
                .orElseGet(() -> ResponseEntity.status(r.status()).body(r));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> buscar(@PathVariable String id) {
        return repositorio.porId(id)
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok(PagamentoJson.de(p)))
                .orElseGet(() -> problema(HttpStatus.NOT_FOUND, "nao-encontrado", "pagamento " + id));
    }

    /** Erros no formato Problem Details (RFC 9457), suportado nativamente pelo Spring 6+. */
    private static ResponseEntity<ProblemDetail> problema(HttpStatus status, String tipo, String detalhe) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detalhe);
        pd.setType(URI.create("https://exemplos.local/problemas/" + tipo));
        return ResponseEntity.status(status).body(pd);
    }
}

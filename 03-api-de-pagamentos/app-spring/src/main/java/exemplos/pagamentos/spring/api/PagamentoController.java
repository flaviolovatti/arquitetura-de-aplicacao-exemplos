// Papel no exemplo: a porta de entrada HTTP do app-spring. POST /v1/pagamentos chama o
// CriarPagamento (pedido do app), POST /v1/pagamentos/resultados chama o RegistrarResultadoDoBanco
// (aviso do receptor de webhooks, exemplo 06) e GET /v1/pagamentos/{id} lê o pagamento.
package exemplos.pagamentos.spring.api;

import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco.Resultado;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Modelos.ResultadoDoBanco;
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
import java.util.Map;

/**
 * Adaptador HTTP de entrada. Só traduz: HTTP para comando, resposta do caso de uso para HTTP.
 *
 * <pre>
 * curl -X POST localhost:8084/v1/pagamentos -H 'Idempotency-Key: 7f9c...' -H 'Content-Type: application/json' \
 *      -d '{"banco":"aurora","conta":"ana-001","valor_centavos":12000,"destino":"loja"}'
 * </pre>
 *
 * <p>Para quem nunca usou Spring MVC: {@code @RestController} diz que os métodos desta classe
 * respondem HTTP e que o retorno vira o corpo (JSON); {@code @RequestMapping} é o prefixo das
 * rotas; {@code @PostMapping}/{@code @GetMapping} ligam um método a um verbo e caminho;
 * {@code @RequestBody} converte o JSON do corpo num record; {@code @RequestHeader} lê um
 * cabeçalho. {@code ResponseEntity} deixa escolher status, cabeçalhos e corpo da resposta.
 */
@RestController
@RequestMapping("/v1/pagamentos")
public class PagamentoController {

    /**
     * Corpo do POST. Nomes em snake_case para casar com os outros serviços do repositório.
     * {@code Long} (e não {@code long}) para distinguir "campo ausente" (null) de zero.
     */
    public record PedidoJson(String banco, String conta, Long valor_centavos, String destino) {}

    /** Representação pública do pagamento: o modelo de domínio nunca sai cru pela API (DTO, exemplo 02 do caderno). */
    public record PagamentoJson(String id, String banco, String conta, long valor_centavos, String destino,
                                String referencia, String status, String motivo) {
        static PagamentoJson de(Pagamento p) {
            return new PagamentoJson(p.id(), p.banco(), p.conta(), p.valorCentavos(), p.destino(), p.referencia(),
                    p.status().name(), p.motivo());
        }

        /** O pagamento como a Resposta guardada o descreve: status e motivo do momento em que ela foi gravada. */
        static PagamentoJson de(Pagamento p, Resposta r) {
            return new PagamentoJson(p.id(), p.banco(), p.conta(), p.valorCentavos(), p.destino(), p.referencia(),
                    r.estado(), r.detalhe());
        }
    }

    /** Corpo do aviso do banco, como o receptor de webhooks (exemplo 06) repassa. */
    public record ResultadoJson(String referencia, String status, String motivo) {}

    private final CriarPagamento criarPagamento;
    private final RegistrarResultadoDoBanco registrarResultado;
    private final RepositorioDePagamentos repositorio;

    /** O Spring chama este construtor passando os beans da Composicao (injeção pelo construtor). */
    public PagamentoController(CriarPagamento criarPagamento, RegistrarResultadoDoBanco registrarResultado,
                               RepositorioDePagamentos repositorio) {
        this.criarPagamento = criarPagamento;
        this.registrarResultado = registrarResultado;
        this.repositorio = repositorio;
    }

    /**
     * O app pede um pagamento. Valida o formato aqui (é responsabilidade da borda), delega ao
     * caso de uso e traduz a Resposta: 201 com o pagamento, ou Problem Details para os erros.
     * {@code required = false}: sem o cabeçalho, quem responde 400 é o caso de uso, com a mensagem dele.
     */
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
        // <regiao corpo-da-repeticao>
        // O corpo sai da Resposta, que numa repetição é a guardada junto da chave, na mesma
        // transação que criou o pagamento: status e motivo são os da primeira resposta, mesmo que o
        // pagamento já tenha liquidado. Se o corpo viesse do pagamento relido, uma repetição horas
        // depois veria LIQUIDADO e o cliente não saberia o que a primeira tentativa respondeu.
        // A releitura só completa o que nunca muda depois de criado: banco, conta, valor, destino e
        // referência (os quatro primeiros são também os do pedido, que o hash da chave garante iguais).
        return repositorio.porId(r.pagamentoId())
                .<ResponseEntity<?>>map(p -> ResponseEntity.created(URI.create("/v1/pagamentos/" + p.id())).body(PagamentoJson.de(p, r)))
                .orElseGet(() -> ResponseEntity.status(r.status()).body(r));
        // </regiao corpo-da-repeticao>
    }

    // <regiao endpoint-resultado>
    /**
     * O banco avisou como o pagamento terminou. Quem chama é o receptor de webhooks, que repete
     * enquanto não recebe 2xx e manda para a DLQ o que esgotar as tentativas. Por isso cada
     * resposta diz se vale repetir: 503 sim (a reserva ficou pendente), 409 não (alguém precisa olhar).
     *
     * <pre>
     * curl -X POST localhost:8084/v1/pagamentos/resultados -H 'Content-Type: application/json' \
     *      -d '{"referencia":"E2E97770EA47A5C66D0","status":"LIQUIDADO"}'
     * </pre>
     */
    // O switch sobre o Resultado sealed não tem default: se alguém criar um sétimo caso no núcleo,
    // este arquivo para de compilar até alguém decidir qual status HTTP ele merece.
    @PostMapping("/resultados")
    public ResponseEntity<?> registrarResultado(@RequestBody ResultadoJson corpo) {
        return switch (registrarResultado.executar(new ResultadoDoBanco(corpo.referencia(), corpo.status(), corpo.motivo()))) {
            case Resultado.Aplicado a -> ResponseEntity.ok(Map.of("pagamento_id", a.pagamentoId(), "status", a.status(), "efeito", "aplicado"));
            case Resultado.JaAplicado j -> ResponseEntity.ok(Map.of("pagamento_id", j.pagamentoId(), "status", j.status(), "efeito", "ja-aplicado"));
            case Resultado.NaoEncontrado n -> problema(HttpStatus.NOT_FOUND, "referencia-desconhecida", "nenhum pagamento com a referência " + n.referencia());
            case Resultado.Conflito c -> problema(HttpStatus.CONFLICT, "resultado-conflitante", c.detalhe());
            case Resultado.Invalido i -> problema(HttpStatus.BAD_REQUEST, "resultado-invalido", i.detalhe());
            case Resultado.ReservaPendente r -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "5")
                    .body(problema(HttpStatus.SERVICE_UNAVAILABLE, "reserva-pendente",
                            "status " + r.status() + " gravado; a Risk Engine não confirmou o encerramento da reserva").getBody());
        };
    }
    // </regiao endpoint-resultado>

    /** Consulta de um pagamento pelo id. {@code @PathVariable} tira o {id} do caminho. */
    @GetMapping("/{id}")
    public ResponseEntity<?> buscar(@PathVariable String id) {
        return repositorio.porId(id)
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok(PagamentoJson.de(p)))
                .orElseGet(() -> problema(HttpStatus.NOT_FOUND, "nao-encontrado", "pagamento " + id));
    }

    /**
     * Erros no formato Problem Details (RFC 9457), suportado nativamente pelo Spring 6+.
     * {@code ProblemDetail} vira um JSON com {@code type}, {@code title}, {@code status} e
     * {@code detail}. O {@code type} é uma URI estável por tipo de erro: o cliente decide o que
     * fazer por ela, e não pelo texto do {@code detail}, que pode mudar.
     */
    private static ResponseEntity<ProblemDetail> problema(HttpStatus status, String tipo, String detalhe) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detalhe);
        pd.setType(URI.create("https://exemplos.local/problemas/" + tipo));
        return ResponseEntity.status(status).body(pd);
    }
}

// Papel no exemplo: a borda HTTP da Risk Engine. O servidor expõe as rotas dos contratos 4.1
// e 4.2 da especificação (ingestão de SaldoLido vinda do conector 01, decisões pedidas pela API
// de pagamentos 03, encerramento de reserva e auditoria) e o cliente lê saldo direto no
// conector quando o guardado está velho. Converte JSON (via Json) em tipos do domínio e chama
// o MotorDeRisco; nenhuma regra de negócio mora aqui. Quem monta tudo é o RiskEngineApp.
package exemplos.risco.adaptadores;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import exemplos.risco.aplicacao.AvaliadorDeRisco;
import exemplos.risco.aplicacao.MotorDeRisco;
import exemplos.risco.aplicacao.Portas.ArmazemDeSaldos;
import exemplos.risco.aplicacao.Portas.Auditoria;
import exemplos.risco.aplicacao.Portas.LeitorDeSaldo;
import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;
import exemplos.risco.dominio.Tipos.RegistroDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

/** Adaptadores HTTP: a API de entrada (servidor) e o leitor de saldo via conector (cliente). */
public final class Http {
    private Http() {}

    // <regiao api-http>
    /**
     * API HTTP da Risk Engine usando o servidor embutido do JDK. Cada requisição roda numa
     * virtual thread (Java 21+): dá para escrever código bloqueante simples (esperar o conector,
     * esperar o banco de dados) e ainda assim atender milhares de requisições simultâneas,
     * sem pool de threads para dimensionar e sem programação reativa.
     */
    public static HttpServer servidor(int porta, AvaliadorDeRisco avaliador, MotorDeRisco motor,
                                      ArmazemDeSaldos armazem, Auditoria auditoria) throws IOException {
        HttpServer srv = HttpServer.create(new InetSocketAddress(porta), 0); // porta 0: o sistema escolhe uma livre (os testes usam)
        // Uma virtual thread nova por requisição: é barata (não é uma thread do sistema
        // operacional), e quando ela bloqueia esperando I/O, a thread do SO fica livre para outra.
        srv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        // </regiao api-http>

        // POST /v1/ingestao/saldos (contrato 4.1): o conector publica cada saldo que leu.
        // Responde 202 com aceito=false quando o snapshot é duplicado ou mais velho: não é erro,
        // o conector não deve repetir.
        srv.createContext("/v1/ingestao/saldos", ex -> tratar(ex, "POST", () -> {
            var j = Json.objeto(corpo(ex));
            // Os casts falham com ClassCastException se o tipo vier errado, e o tratar responde 400.
            var s = new SnapshotDeSaldo((String) j.get("id_evento"), (String) j.get("banco"), (String) j.get("conta"),
                    ((Number) j.get("disponivel_centavos")).longValue(), Instant.parse((String) j.get("lido_em")));
            return new Resposta(202, Map.of("aceito", armazem.aceitar(s)));
        }));

        // POST /v1/decisoes (contrato 4.2): a API de pagamentos pergunta se pode gastar.
        // Sempre 200 quando o pedido é válido: negar é uma resposta de negócio, não um erro HTTP.
        srv.createContext("/v1/decisoes", ex -> tratar(ex, "POST", () -> {
            var j = Json.objeto(corpo(ex));
            var p = new PedidoDeDecisao((String) j.get("id_transacao"), (String) j.get("banco"), (String) j.get("conta"),
                    ((Number) j.get("valor_centavos")).longValue(), (String) j.getOrDefault("destino", ""));
            return new Resposta(200, paraJson(avaliador.decidir(p)));
        }));

        // POST /v1/reservas/{id}/encerrar: a API de pagamentos avisa que o pagamento liquidou ou falhou.
        srv.createContext("/v1/reservas/", ex -> tratar(ex, "POST", () -> {
            // "/v1/reservas/ID/encerrar".split("/") dá ["", "v1", "reservas", ID, "encerrar"].
            // O 404 para reserva inexistente deixa o encerramento idempotente para quem chama:
            // a API de pagamentos trata 404 como "já encerrada".
            String[] partes = ex.getRequestURI().getPath().split("/");
            if (partes.length != 5 || !partes[4].equals("encerrar")) return new Resposta(404, Map.of("erro", "rota"));
            return motor.encerrarReserva(partes[3]) ? new Resposta(200, Map.of("encerrada", true)) : new Resposta(404, Map.of("erro", "reserva não encontrada"));
        }));

        // GET /v1/auditoria?banco=&conta=: as decisões de uma conta (ou todas, sem "conta").
        srv.createContext("/v1/auditoria", ex -> tratar(ex, "GET", () -> {
            var q = consulta(ex.getRequestURI());
            List<RegistroDeDecisao> regs = q.containsKey("conta") ? auditoria.daConta(q.get("banco"), q.get("conta")) : auditoria.todos();
            return new Resposta(200, regs.stream().map(Http::paraJson).toList());
        }));

        // Verificação de vida, para orquestradores e para o "rodando tudo junto".
        srv.createContext("/saude", ex -> tratar(ex, "GET", () -> new Resposta(200, Map.of("status", "ok"))));
        return srv;
    }

    /** O que uma rota devolve: status HTTP e um corpo que o Json sabe escrever. */
    record Resposta(int status, Object corpo) {}

    /** O trabalho de uma rota. Pode lançar qualquer exceção: o {@code tratar} converte em status. */
    interface Acao {
        Resposta executar() throws Exception;
    }

    /**
     * Moldura comum a todas as rotas: confere o método, roda a ação e traduz exceções em
     * status. Pedido malformado (campo faltando, tipo errado, JSON quebrado, valor inválido)
     * vira 400 no formato Problem Details (RFC 9457, {@code type}/{@code title}/{@code status}/{@code detail});
     * o resto vira 500.
     */
    private static void tratar(HttpExchange ex, String metodo, Acao acao) throws IOException {
        Resposta r;
        try {
            r = ex.getRequestMethod().equals(metodo) ? acao.executar() : new Resposta(405, Map.of("erro", "método não permitido"));
        } catch (IllegalArgumentException | NullPointerException | ClassCastException e) {
            r = new Resposta(400, Map.of("type", "https://exemplos.local/problemas/pedido-invalido", "title", "Pedido inválido",
                    "status", 400, "detail", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            r = new Resposta(500, Map.of("erro", String.valueOf(e)));
        }
        byte[] b = Json.escrever(r.corpo()).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", r.status() == 400 ? "application/problem+json" : "application/json");
        ex.sendResponseHeaders(r.status(), b.length); // o tamanho exato evita resposta em pedaços (chunked)
        // try-with-resources: o fluxo é fechado ao sair do bloco, mesmo com exceção; fechar encerra a resposta.
        try (var out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    /** Lê o corpo inteiro da requisição como texto UTF-8. */
    private static String corpo(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Transforma {@code banco=aurora&conta=ana-001} num mapa, decodificando os valores (%20 etc.). */
    private static Map<String, String> consulta(URI uri) {
        Map<String, String> m = new HashMap<>();
        if (uri.getRawQuery() == null) return m;
        for (String par : uri.getRawQuery().split("&")) {
            String[] kv = par.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    /**
     * A decisão no formato do contrato 4.2: {@code id_transacao}, {@code decisao},
     * {@code id_reserva} (só quando há reserva) e {@code motivos}. LinkedHashMap mantém a
     * ordem dos campos no JSON.
     */
    public static Map<String, Object> paraJson(Decisao d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id_transacao", d.idTransacao());
        m.put("decisao", d.nome());
        // instanceof com padrão: testa o tipo e, se for, já dá a variável "a" daquele tipo.
        if (d instanceof Decisao.Aprovada a && a.idReserva() != null) m.put("id_reserva", a.idReserva());
        m.put("motivos", d.motivos().stream().map(mo -> Map.of("codigo", mo.codigo(), "descricao", mo.descricao())).toList());
        return m;
    }

    /** Um registro de auditoria: a decisão mais tudo o que a explicou (versão, saldo usado, sombra, duração). */
    private static Map<String, Object> paraJson(RegistroDeDecisao r) {
        Map<String, Object> m = new LinkedHashMap<>(paraJson(r.decisao()));
        m.put("valor_centavos", r.pedido().valorCentavos());
        m.put("versao_politica", r.versaoPolitica());
        m.put("decidida_em", r.decididaEm().toString());
        m.put("saldo_lido_em", r.snapshotLidoEm() == null ? null : r.snapshotLidoEm().toString());
        m.put("saldo_considerado_centavos", r.saldoConsideradoCentavos());
        m.put("desafiante", r.decisaoDesafiante() == null ? null : r.decisaoDesafiante().nome());
        m.put("duracao_micros", r.duracaoMicros());
        return m;
    }

    // <regiao leitor-http>
    /**
     * Lê o saldo direto no conector (exemplo 01), com o orçamento de tempo como timeout da
     * requisição. Qualquer falha vira "não consegui": quem decide o que fazer é a política,
     * não o adaptador.
     */
    public static final class LeitorDeSaldoViaConector implements LeitorDeSaldo {
        private final String urlConector;
        // connectTimeout limita só o estabelecimento da conexão; o prazo da resposta inteira é
        // o timeout por requisição, igual ao orçamento (abaixo).
        private final HttpClient cliente = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(200)).build();

        /** @param urlConector base do conector bancário (exemplo 01), por exemplo http://localhost:8082 */
        public LeitorDeSaldoViaConector(String urlConector) {
            this.urlConector = urlConector;
        }

        @Override
        public Optional<SnapshotDeSaldo> lerAgora(String banco, String conta, Duration orcamento) {
            try {
                var req = HttpRequest.newBuilder(URI.create(urlConector + "/v1/contas/" + banco + "/" + conta + "/saldo"))
                        .timeout(orcamento).GET().build();
                var resp = cliente.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) return Optional.empty();
                var j = Json.objeto(resp.body());
                return Optional.of(new SnapshotDeSaldo("leitura-direta", banco, conta,
                        ((Number) j.get("disponivel_centavos")).longValue(), Instant.parse((String) j.get("lido_em"))));
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            } catch (InterruptedException e) {
                // Restaura a marca de interrupção: quem está acima (o servidor desligando) ainda
                // precisa saber que a thread foi interrompida.
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }
    // </regiao leitor-http>
}

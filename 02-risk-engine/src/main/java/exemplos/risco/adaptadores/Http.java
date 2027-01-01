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
        HttpServer srv = HttpServer.create(new InetSocketAddress(porta), 0);
        srv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        // </regiao api-http>

        srv.createContext("/v1/ingestao/saldos", ex -> tratar(ex, "POST", () -> {
            var j = Json.objeto(corpo(ex));
            var s = new SnapshotDeSaldo((String) j.get("id_evento"), (String) j.get("banco"), (String) j.get("conta"),
                    ((Number) j.get("disponivel_centavos")).longValue(), Instant.parse((String) j.get("lido_em")));
            return new Resposta(202, Map.of("aceito", armazem.aceitar(s)));
        }));

        srv.createContext("/v1/decisoes", ex -> tratar(ex, "POST", () -> {
            var j = Json.objeto(corpo(ex));
            var p = new PedidoDeDecisao((String) j.get("id_transacao"), (String) j.get("banco"), (String) j.get("conta"),
                    ((Number) j.get("valor_centavos")).longValue(), (String) j.getOrDefault("destino", ""));
            return new Resposta(200, paraJson(avaliador.decidir(p)));
        }));

        // POST /v1/reservas/{id}/encerrar: a API de pagamentos avisa que o pagamento liquidou ou falhou.
        srv.createContext("/v1/reservas/", ex -> tratar(ex, "POST", () -> {
            String[] partes = ex.getRequestURI().getPath().split("/");
            if (partes.length != 5 || !partes[4].equals("encerrar")) return new Resposta(404, Map.of("erro", "rota"));
            return motor.encerrarReserva(partes[3]) ? new Resposta(200, Map.of("encerrada", true)) : new Resposta(404, Map.of("erro", "reserva não encontrada"));
        }));

        srv.createContext("/v1/auditoria", ex -> tratar(ex, "GET", () -> {
            var q = consulta(ex.getRequestURI());
            List<RegistroDeDecisao> regs = q.containsKey("conta") ? auditoria.daConta(q.get("banco"), q.get("conta")) : auditoria.todos();
            return new Resposta(200, regs.stream().map(Http::paraJson).toList());
        }));

        srv.createContext("/saude", ex -> tratar(ex, "GET", () -> new Resposta(200, Map.of("status", "ok"))));
        return srv;
    }

    record Resposta(int status, Object corpo) {}

    interface Acao {
        Resposta executar() throws Exception;
    }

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
        ex.sendResponseHeaders(r.status(), b.length);
        try (var out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    private static String corpo(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> consulta(URI uri) {
        Map<String, String> m = new HashMap<>();
        if (uri.getRawQuery() == null) return m;
        for (String par : uri.getRawQuery().split("&")) {
            String[] kv = par.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    public static Map<String, Object> paraJson(Decisao d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id_transacao", d.idTransacao());
        m.put("decisao", d.nome());
        if (d instanceof Decisao.Aprovada a && a.idReserva() != null) m.put("id_reserva", a.idReserva());
        m.put("motivos", d.motivos().stream().map(mo -> Map.of("codigo", mo.codigo(), "descricao", mo.descricao())).toList());
        return m;
    }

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
        private final HttpClient cliente = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(200)).build();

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
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }
    // </regiao leitor-http>
}

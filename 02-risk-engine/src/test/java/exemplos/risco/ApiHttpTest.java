package exemplos.risco;

import exemplos.risco.adaptadores.EmMemoria;
import exemplos.risco.adaptadores.Http;
import exemplos.risco.adaptadores.Json;
import exemplos.risco.aplicacao.MotorDeRisco;
import exemplos.risco.aplicacao.Reservas;
import exemplos.risco.dominio.Politica;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Teste de ponta a ponta da API: ingere um saldo como o conector faria e pede uma decisão. */
class ApiHttpTest {

    @Test
    @DisplayName("ingestão seguida de decisão, pelo HTTP")
    void ingestaoEDecisao() throws Exception {
        Clock relogio = Clock.systemUTC();
        var armazem = new EmMemoria.Armazem();
        var auditoria = new EmMemoria.AuditoriaEmMemoria();
        var motor = new MotorDeRisco(Politica.padrao(), null, armazem, new EmMemoria.LeitorFalso(relogio), new Reservas(relogio), auditoria, relogio);
        var srv = Http.servidor(0, motor, motor, armazem, auditoria);
        srv.start();
        try {
            String base = "http://localhost:" + srv.getAddress().getPort();
            var cliente = HttpClient.newHttpClient();

            String saldo = Json.escrever(Map.of("id_evento", "e1", "banco", "aurora", "conta", "ana-001",
                    "disponivel_centavos", 150_000, "lido_em", Instant.now().toString()));
            var r1 = cliente.send(post(base + "/v1/ingestao/saldos", saldo), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, r1.statusCode());

            String pedido = Json.escrever(Map.of("id_transacao", "tx-1", "banco", "aurora", "conta", "ana-001", "valor_centavos", 12_000));
            var r2 = cliente.send(post(base + "/v1/decisoes", pedido), HttpResponse.BodyHandlers.ofString());
            var corpo = Json.objeto(r2.body());
            assertEquals("APROVADA", corpo.get("decisao"));
            assertEquals("SALDO_OK", ((Map<?, ?>) ((List<?>) corpo.get("motivos")).getFirst()).get("codigo"));

            var r3 = cliente.send(post(base + "/v1/decisoes", "{\"banco\":\"aurora\"}"), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, r3.statusCode());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    @DisplayName("o JSON mínimo lê o que escreve")
    void jsonIdaEVolta() {
        var m = Json.objeto("{\"a\": 1, \"b\": [true, null, \"x\\\"y\"], \"c\": {\"d\": 2.5}}");
        assertEquals(1L, m.get("a"));
        assertEquals("{\"a\":1,\"b\":[true,null,\"x\\\"y\"],\"c\":{\"d\":2.5}}", Json.escrever(m));
    }

    private static HttpRequest post(String url, String corpo) {
        return HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(corpo)).build();
    }
}

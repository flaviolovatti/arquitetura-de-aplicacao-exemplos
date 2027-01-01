// Papel no exemplo: testa a borda HTTP (adaptadores/Http) e o JSON mínimo (adaptadores/Json)
// com um servidor de verdade numa porta livre. As regras de decisão são testadas em
// MotorDeRiscoTest; aqui o que importa é a tradução entre HTTP e o caso de uso.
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

    // Garantia: o contrato HTTP funciona de ponta a ponta. Como prova: ingere um saldo de
    // R$ 1.500 como o conector faria (202), pede uma decisão de R$ 120 (APROVADA, SALDO_OK) e
    // manda um pedido sem campos obrigatórios (400 em vez de 500).
    @Test
    @DisplayName("ingestão seguida de decisão, pelo HTTP")
    void ingestaoEDecisao() throws Exception {
        Clock relogio = Clock.systemUTC();
        var armazem = new EmMemoria.Armazem();
        var auditoria = new EmMemoria.AuditoriaEmMemoria();
        var motor = new MotorDeRisco(Politica.padrao(), null, armazem, new EmMemoria.LeitorFalso(relogio), new Reservas(relogio), auditoria, relogio);
        var srv = Http.servidor(0, motor, motor, armazem, auditoria); // porta 0: o sistema escolhe uma livre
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
            srv.stop(0); // no finally: mesmo se uma asserção falhar, a porta é liberada
        }
    }

    // Garantia: o que o Json lê, ele escreve igual. Como prova: um objeto com número, lista,
    // booleano, null, aspas escapadas e objeto aninhado volta ao mesmo texto (sem espaços).
    @Test
    @DisplayName("o JSON mínimo lê o que escreve")
    void jsonIdaEVolta() {
        var m = Json.objeto("{\"a\": 1, \"b\": [true, null, \"x\\\"y\"], \"c\": {\"d\": 2.5}}");
        assertEquals(1L, m.get("a"));
        assertEquals("{\"a\":1,\"b\":[true,null,\"x\\\"y\"],\"c\":{\"d\":2.5}}", Json.escrever(m));
    }

    /** Monta um POST com o corpo em texto. */
    private static HttpRequest post(String url, String corpo) {
        return HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(corpo)).build();
    }
}

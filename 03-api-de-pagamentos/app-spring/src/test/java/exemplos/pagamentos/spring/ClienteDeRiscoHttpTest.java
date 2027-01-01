// Papel no exemplo: testa o adaptador HTTP da Risk Engine (Integracoes.ClienteDeRiscoHttp) sem
// subir servidor: o MockRestServiceServer do Spring intercepta as chamadas do RestClient e devolve
// respostas roteirizadas.
package exemplos.pagamentos.spring;

import exemplos.pagamentos.spring.integracao.Integracoes.ClienteDeRiscoHttp;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** O cliente da Risk Engine trata "reserva não encontrada" como trabalho já feito, e só isso. */
class ClienteDeRiscoHttpTest {

    // Garantia: encerrar é idempotente do lado do cliente, sem esconder falha de verdade. Prova:
    // o servidor falso espera três chamadas, nesta ordem; 200 e 404 não lançam, 503 lança (e o caso
    // de uso transforma em ReservaPendente). verify() falha se alguma chamada esperada não veio.
    @Test
    void encerrarReserva() {
        var builder = RestClient.builder().baseUrl("http://risk");
        var servidor = MockRestServiceServer.bindTo(builder).build(); // liga o servidor falso ao builder antes do build() do cliente
        var cliente = new ClienteDeRiscoHttp(builder.build());

        servidor.expect(requestTo("http://risk/v1/reservas/rsv-1/encerrar")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess());
        servidor.expect(requestTo("http://risk/v1/reservas/rsv-1/encerrar")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        servidor.expect(requestTo("http://risk/v1/reservas/rsv-2/encerrar")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertDoesNotThrow(() -> cliente.encerrar("rsv-1"));
        assertDoesNotThrow(() -> cliente.encerrar("rsv-1"));               // já encerrada
        assertThrows(RestClientException.class, () -> cliente.encerrar("rsv-2")); // Risk Engine fora: o caso de uso vê e responde 503
        servidor.verify();
    }
}

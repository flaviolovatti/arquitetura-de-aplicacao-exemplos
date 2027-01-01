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

    @Test
    void encerrarReserva() {
        var builder = RestClient.builder().baseUrl("http://risk");
        var servidor = MockRestServiceServer.bindTo(builder).build();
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

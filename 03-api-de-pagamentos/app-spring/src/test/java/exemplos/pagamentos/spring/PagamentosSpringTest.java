package exemplos.pagamentos.spring;

import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.Portas.ClienteDeRisco;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.RelayDoOutbox;
import exemplos.pagamentos.dominio.Modelos.DecisaoDeRisco;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.modulith.core.ApplicationModules;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Sobe o contexto Spring com H2 e uma Risk Engine falsa, e confere que os adaptadores JDBC
 * cumprem o que o núcleo espera (idempotência e outbox de verdade, com SQL de verdade).
 */
@SpringBootTest(properties = "exemplos.outbox.intervalo-ms=3600000") // o teste roda o relay na mão
class PagamentosSpringTest {

    @TestConfiguration
    static class RiscoFalso {
        @Bean
        @Primary
        ClienteDeRisco riscoQueAprova() {
            return (id, banco, conta, valor, destino) -> new DecisaoDeRisco.Aprovada("rsv-" + id);
        }
    }

    @Autowired CriarPagamento criarPagamento;
    @Autowired RepositorioDePagamentos repositorio;
    @Autowired Outbox outbox;
    @Autowired RelayDoOutbox relay;

    @Test
    void idempotenciaEOutboxComJdbc() {
        var pedido = new PedidoDePagamento("aurora", "ana-001", 12_000, "loja");
        var primeira = criarPagamento.executar("chave-spring-1", pedido);
        var segunda = criarPagamento.executar("chave-spring-1", pedido);

        assertEquals(primeira, segunda);
        assertEquals(1, repositorio.todos().size());
        assertEquals(1, outbox.pendentes(10).size());
        assertEquals(1, relay.executarUmaVez());
        assertEquals(0, outbox.pendentes(10).size());
    }

    @Test
    void modulosSemCiclos() {
        // Spring Modulith: cada subpacote de exemplos.pagamentos.spring é um módulo, e a
        // verificação falha se houver ciclo ou acesso a tipos internos de outro módulo.
        ApplicationModules.of(PagamentosApplication.class).verify();
    }
}

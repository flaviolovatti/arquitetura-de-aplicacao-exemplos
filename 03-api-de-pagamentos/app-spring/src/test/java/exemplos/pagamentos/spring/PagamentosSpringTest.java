package exemplos.pagamentos.spring;

import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.dominio.Pagamento;
import exemplos.pagamentos.spring.api.PagamentoController;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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

        @Bean
        @Primary
        EncerradorQueAnota encerradorQueAnota() {
            return new EncerradorQueAnota();
        }
    }

    /** Anota as reservas encerradas, no lugar da Risk Engine de verdade. */
    static class EncerradorQueAnota implements EncerradorDeReserva {
        final List<String> encerradas = new CopyOnWriteArrayList<>();

        @Override
        public void encerrar(String idReserva) {
            encerradas.add(idReserva);
        }
    }

    @Autowired CriarPagamento criarPagamento;
    @Autowired RepositorioDePagamentos repositorio;
    @Autowired Outbox outbox;
    @Autowired RelayDoOutbox relay;
    @Autowired PagamentoController controller;
    @Autowired EncerradorQueAnota encerrador;

    @Test
    void resultadoDoBancoComJdbc() {
        var criado = criarPagamento.executar("chave-spring-2", new PedidoDePagamento("aurora", "ana-001", 5_000, "loja"));
        Pagamento p = repositorio.porId(criado.pagamentoId()).orElseThrow();
        var aviso = new PagamentoController.ResultadoJson(p.referencia(), "LIQUIDADO", null);

        assertEquals(200, controller.registrarResultado(aviso).getStatusCode().value());
        assertEquals(200, controller.registrarResultado(aviso).getStatusCode().value()); // repetição
        assertEquals(Pagamento.Status.LIQUIDADO, repositorio.porReferencia(p.referencia()).orElseThrow().status());
        assertEquals(2, encerrador.encerradas.stream().filter(p.idReservaNoRisco()::equals).count());
        assertEquals(1, outbox.pendentes(50).stream().filter(e -> e.tipo().equals("PagamentoLiquidado")).count());

        var rejeitado = new PagamentoController.ResultadoJson(p.referencia(), "REJEITADO", "tarde demais");
        assertEquals(409, controller.registrarResultado(rejeitado).getStatusCode().value());
        assertEquals(404, controller.registrarResultado(new PagamentoController.ResultadoJson("E2E-NADA", "LIQUIDADO", null))
                .getStatusCode().value());
    }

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

// Papel no exemplo: o teste de integração do app-spring. Sobe a aplicação inteira com H2 em memória
// (o schema.sql roda de verdade) e confere que os adaptadores JDBC e o controller cumprem o que os
// testes do núcleo provam com EmMemoria. Também roda a verificação de módulos do Spring Modulith.
package exemplos.pagamentos.spring;

import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.dominio.Pagamento;
import exemplos.pagamentos.spring.api.PagamentoController;
import exemplos.pagamentos.spring.persistencia.Jdbc;
import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia.Situacao;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.jdbc.core.simple.JdbcClient;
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
 *
 * <p>{@code @SpringBootTest} sobe o contexto completo, como em produção, mas sem abrir porta
 * HTTP; os testes chamam os beans direto, injetados com {@code @Autowired}. O contexto é
 * compartilhado entre os testes, por isso cada um usa chaves diferentes.
 */
@SpringBootTest(properties = "exemplos.outbox.intervalo-ms=3600000") // o teste roda o relay na mão
class PagamentosSpringTest {

    /**
     * Beans extras só para o teste. {@code @Primary}: quando há dois beans do mesmo tipo (o de
     * verdade, da Composicao, e este), o Spring injeta este. Assim ninguém chama a Risk Engine.
     */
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
    @Autowired JdbcClient jdbc;
    @Autowired Clock relogio;

    // Garantia: o aviso do banco pelo controller, com SQL de verdade (seção 4.6.1). Prova: 200 e 200
    // na repetição, status LIQUIDADO lido do banco, encerrar chamado 2 vezes, 1 evento na outbox;
    // REJEITADO depois disso dá 409 e uma referência inexistente dá 404.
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

    // Garantia: idempotência e outbox valem com as tabelas reais (chave primária, identidade da
    // outbox). Prova: duas chamadas com a mesma chave dão a mesma Resposta, 1 pagamento e 1 evento
    // pendente; uma rodada do relay publica 1 e deixa 0 pendentes.
    @Test
    void idempotenciaEOutboxComJdbc() {
        var pedido = new PedidoDePagamento("aurora", "ana-001", 12_000, "loja");
        var primeira = criarPagamento.executar("chave-spring-1", pedido);
        var segunda = criarPagamento.executar("chave-spring-1", pedido);

        assertEquals(primeira, segunda);
        // O contexto é compartilhado: outros testes também criam pagamentos, por isso conta só os deste.
        assertEquals(1, repositorio.todos().stream().filter(p -> p.id().equals(primeira.pagamentoId())).count());
        assertEquals(1, outbox.pendentes(50).stream().filter(e -> e.pagamentoId().equals(primeira.pagamentoId())).count());
        relay.executarUmaVez();
        assertEquals(0, outbox.pendentes(50).size());
    }

    // Garantia: a repetição devolve a mesma resposta, mesmo depois de o pagamento mudar (contrato
    // 4.3). Prova: cria pelo controller, o banco avisa LIQUIDADO, e o POST repetido com a mesma chave
    // e o mesmo corpo devolve 201 com o corpo idêntico ao da primeira resposta (status APROVADO).
    @Test
    void repeticaoTardiaDevolveOCorpoDaPrimeiraResposta() {
        var corpo = new PagamentoController.PedidoJson("aurora", "bia-002", 7_000L, "loja");
        var primeira = controller.criar("chave-spring-3", corpo);
        var criado = (PagamentoController.PagamentoJson) primeira.getBody();
        assertEquals("APROVADO", criado.status());

        // Horas depois: o banco avisa que liquidou. O pagamento muda; a resposta guardada, não.
        controller.registrarResultado(new PagamentoController.ResultadoJson(criado.referencia(), "LIQUIDADO", null));
        assertEquals(Pagamento.Status.LIQUIDADO, repositorio.porId(criado.id()).orElseThrow().status());

        var repeticao = controller.criar("chave-spring-3", corpo);
        assertEquals(201, repeticao.getStatusCode().value());
        assertEquals(primeira.getHeaders().getLocation(), repeticao.getHeaders().getLocation());
        assertEquals(criado, repeticao.getBody());
    }

    // Garantia: perder o INSERT para um dono que libera a chave logo em seguida não vira 500.
    // Prova: um JdbcClient "com corrida" faz o dono liberar a chave exatamente entre o INSERT que
    // falhou e o SELECT; o segundo pedido recebe Nova (tentou o INSERT de novo e ganhou a chave).
    @Test
    void chaveLiberadaEntreOInsertEOSelect() {
        var dono = new Jdbc.Idempotencia(jdbc, relogio, Duration.ofSeconds(30));
        assertEquals(new Situacao.Nova(), dono.iniciar("chave-spring-4", "h"));

        // Proxy: um JdbcClient que repassa tudo ao de verdade, mas, no primeiro SELECT, antes deixa o
        // dono liberar a chave. É a janela de corrida, reproduzida sem threads nem sleep.
        var liberou = new AtomicBoolean();
        var comCorrida = (JdbcClient) Proxy.newProxyInstance(JdbcClient.class.getClassLoader(), new Class<?>[]{JdbcClient.class},
                (proxy, metodo, args) -> {
                    if (metodo.getName().equals("sql") && ((String) args[0]).startsWith("SELECT") && liberou.compareAndSet(false, true)) {
                        dono.liberar("chave-spring-4");
                    }
                    try {
                        return metodo.invoke(jdbc, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var segundo = new Jdbc.Idempotencia(comCorrida, relogio, Duration.ofSeconds(30));

        assertEquals(new Situacao.Nova(), segundo.iniciar("chave-spring-4", "h"));
        assertEquals(true, liberou.get()); // a corrida aconteceu mesmo
        assertEquals(new Situacao.EmAndamento(), dono.iniciar("chave-spring-4", "h")); // agora a chave é do segundo
    }

    // Garantia: as fronteiras entre api, persistencia, integracao e configuracao. Prova: o Spring
    // Modulith analisa as dependências entre pacotes e verify() lança se achar ciclo ou violação.
    @Test
    void modulosSemCiclos() {
        // Spring Modulith: cada subpacote de exemplos.pagamentos.spring é um módulo, e a
        // verificação falha se houver ciclo ou acesso a tipos internos de outro módulo.
        ApplicationModules.of(PagamentosApplication.class).verify();
    }
}

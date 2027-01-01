// Papel no exemplo: testes do caso de uso RegistrarResultadoDoBanco (o aviso do banco que chega
// pelo receptor 06), com os adaptadores em memória. Cada teste cria o pagamento com CriarPagamento,
// como na vida real, e depois manda o aviso. Versão com JDBC e controller: PagamentosSpringTest.
package exemplos.pagamentos;

import exemplos.pagamentos.adaptadores.EmMemoria;
import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco.Resultado;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.ResultadoDoBanco;
import exemplos.pagamentos.dominio.Pagamento;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Uma instância nova por teste (regra do JUnit): banco e Risk Engine falsos começam vazios. */
class RegistrarResultadoDoBancoTest {

    final Clock relogio = Clock.systemUTC();
    final EmMemoria db = new EmMemoria(relogio);
    final EmMemoria.RiscoFalso risco = new EmMemoria.RiscoFalso(50_000);
    final CriarPagamento criar = new CriarPagamento(db.idempotencia, db.repositorio, db.outboxPorta, db, risco, relogio);
    final RegistrarResultadoDoBanco registrar = new RegistrarResultadoDoBanco(db.repositorio, db.outboxPorta, db, risco, relogio);

    /** Cria um pagamento aprovado (com reserva aberta na Risk Engine falsa) e o lê de volta do "banco". */
    Pagamento aprovado(String chave, long valor) {
        String id = criar.executar(chave, new PedidoDePagamento("aurora", "ana-001", valor, "loja")).pagamentoId();
        return db.repositorio.porId(id).orElseThrow();
    }

    /** Quantos eventos do tipo há na outbox. */
    long eventos(String tipo) {
        return db.eventosNaOutbox().stream().map(Evento::tipo).filter(tipo::equals).count();
    }

    @Test
    @DisplayName("LIQUIDADO move o pagamento, grava o evento e encerra a reserva")
    // Garantia: o caminho feliz faz as três coisas. Prova: Resultado.Aplicado, status LIQUIDADO
    // gravado, um evento PagamentoLiquidado e nenhuma reserva aberta.
    void liquida() {
        Pagamento p = aprovado("k1", 12_000);
        var r = registrar.executar(new ResultadoDoBanco(p.referencia(), "LIQUIDADO", null));
        assertEquals(new Resultado.Aplicado(p.id(), "LIQUIDADO"), r);
        assertEquals(Pagamento.Status.LIQUIDADO, db.repositorio.porId(p.id()).orElseThrow().status());
        assertEquals(1, eventos("PagamentoLiquidado"));
        assertTrue(risco.encerradas.contains(p.idReservaNoRisco()));
        assertEquals(0, risco.abertas());
    }

    @Test
    @DisplayName("o aviso repetido não grava de novo, mas encerra a reserva outra vez, por garantia")
    // Garantia: repetir é seguro. Prova: a segunda entrega dá JaAplicado, a outbox continua com 1
    // evento, a Risk Engine recebeu 2 pedidos de encerrar mas só 1 reserva foi encerrada.
    void repetido() {
        Pagamento p = aprovado("k2", 12_000);
        var aviso = new ResultadoDoBanco(p.referencia(), "LIQUIDADO", null);
        registrar.executar(aviso);
        var r = registrar.executar(aviso);
        assertEquals(new Resultado.JaAplicado(p.id(), "LIQUIDADO"), r);
        assertEquals(1, eventos("PagamentoLiquidado"));
        assertEquals(2, risco.pedidosDeEncerrar.get());
        assertEquals(1, risco.encerradas.size());
    }

    @Test
    @DisplayName("REJEITADO libera a reserva e guarda o motivo")
    // Garantia: rejeição também fecha a reserva (o valor volta a ficar disponível). Prova: status
    // REJEITADO com o motivo do banco, evento PagamentoRejeitado e 0 reservas abertas.
    void rejeitado() {
        Pagamento p = aprovado("k3", 12_000);
        registrar.executar(new ResultadoDoBanco(p.referencia(), "REJEITADO", "conta de destino encerrada"));
        Pagamento depois = db.repositorio.porId(p.id()).orElseThrow();
        assertEquals(Pagamento.Status.REJEITADO, depois.status());
        assertEquals("conta de destino encerrada", depois.motivo());
        assertEquals(1, eventos("PagamentoRejeitado"));
        assertEquals(0, risco.abertas());
    }

    @Test
    @DisplayName("Risk Engine fora do ar: o status fica gravado, a reserva fica pendente e a repetição termina o trabalho")
    // Garantia: a falha depois do commit se resolve na repetição. Prova: com a Risk Engine falhando,
    // ReservaPendente, status já LIQUIDADO e 1 reserva aberta; ao voltar, a mesma entrega dá
    // JaAplicado, fecha a reserva e não grava um segundo evento.
    void riscoForaDoAr() {
        Pagamento p = aprovado("k4", 12_000);
        var aviso = new ResultadoDoBanco(p.referencia(), "LIQUIDADO", null);
        risco.falharAoEncerrar = true;
        assertInstanceOf(Resultado.ReservaPendente.class, registrar.executar(aviso));
        assertEquals(Pagamento.Status.LIQUIDADO, db.repositorio.porId(p.id()).orElseThrow().status());
        assertEquals(1, risco.abertas());

        risco.falharAoEncerrar = false;
        assertInstanceOf(Resultado.JaAplicado.class, registrar.executar(aviso));
        assertEquals(0, risco.abertas());
        assertEquals(1, eventos("PagamentoLiquidado"));
    }

    @Test
    @DisplayName("aviso que contradiz o estado é conflito e não muda nada")
    // Garantia: um aviso contraditório não sobrescreve o que já aconteceu. Prova: LIQUIDADO depois de
    // REJEITADO é Conflito e o status continua REJEITADO; LIQUIDADO de um pagamento NEGADO também.
    void conflito() {
        Pagamento p = aprovado("k5", 12_000);
        registrar.executar(new ResultadoDoBanco(p.referencia(), "REJEITADO", "saldo"));
        var r = registrar.executar(new ResultadoDoBanco(p.referencia(), "LIQUIDADO", null));
        assertInstanceOf(Resultado.Conflito.class, r);
        assertEquals(Pagamento.Status.REJEITADO, db.repositorio.porId(p.id()).orElseThrow().status());
        assertEquals(0, eventos("PagamentoLiquidado"));

        String negado = criar.executar("k6", new PedidoDePagamento("aurora", "ana-001", 90_000, "loja")).pagamentoId();
        String ref = db.repositorio.porId(negado).orElseThrow().referencia();
        assertInstanceOf(Resultado.Conflito.class, registrar.executar(new ResultadoDoBanco(ref, "LIQUIDADO", null)));
    }

    @Test
    @DisplayName("referência desconhecida é 404; status intermediário ou sem referência é inválido")
    // Garantia: o contrato da seção 4.6.1 para entradas ruins. Prova: referência inexistente dá
    // NaoEncontrado (404); status intermediário ou referência em branco dão Invalido (400).
    void validacoes() {
        assertInstanceOf(Resultado.NaoEncontrado.class, registrar.executar(new ResultadoDoBanco("E2E-NAO-EXISTE", "LIQUIDADO", null)));
        assertInstanceOf(Resultado.Invalido.class, registrar.executar(new ResultadoDoBanco("E2E-X", "EM_PROCESSAMENTO", null)));
        assertInstanceOf(Resultado.Invalido.class, registrar.executar(new ResultadoDoBanco(" ", "LIQUIDADO", null)));
    }
}

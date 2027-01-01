package exemplos.pagamentos;

import exemplos.pagamentos.adaptadores.EmMemoria;
import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.Portas;
import exemplos.pagamentos.aplicacao.RelayDoOutbox;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CriarPagamentoTest {

    final Clock relogio = Clock.systemUTC();
    final EmMemoria db = new EmMemoria(relogio);
    final EmMemoria.RiscoFalso risco = new EmMemoria.RiscoFalso(50_000);
    final CriarPagamento criar = new CriarPagamento(db.idempotencia, db.repositorio, db.outboxPorta, db, risco, relogio);
    final PedidoDePagamento pedido = new PedidoDePagamento("aurora", "ana-001", 10_000, "loja");

    @Test
    @DisplayName("repetir com a mesma chave devolve a mesma resposta e não cria outro pagamento")
    void idempotente() {
        Resposta a = criar.executar("k1", pedido);
        Resposta b = criar.executar("k1", pedido);
        assertEquals(a, b);
        assertEquals(1, db.repositorio.todos().size());
        assertEquals(1, db.outboxPorta.pendentes(10).size());
    }

    @Test
    @DisplayName("sem chave é 400; chave reaproveitada com outro corpo é 422")
    void validacoes() {
        assertEquals(400, criar.executar(" ", pedido).status());
        criar.executar("k2", pedido);
        assertEquals(422, criar.executar("k2", new PedidoDePagamento("aurora", "ana-001", 10_001, "loja")).status());
    }

    @Test
    @DisplayName("negado pelo risco também é gravado e gera evento")
    void negado() {
        Resposta r = criar.executar("k3", new PedidoDePagamento("aurora", "ana-001", 90_000, "loja"));
        assertEquals("NEGADO", r.estado());
        assertEquals("PagamentoNegado", db.outboxPorta.pendentes(10).getFirst().tipo());
    }

    @Test
    @DisplayName("o relay publica pelo menos uma vez e para quando o broker falha")
    void relay() {
        criar.executar("k4", pedido);
        criar.executar("k5", new PedidoDePagamento("aurora", "ana-001", 20_000, "loja"));
        var broker = new EmMemoria.Broker();
        var relay = new RelayDoOutbox(db.outboxPorta, broker);
        broker.falhar = true;
        assertEquals(0, relay.executarUmaVez());
        broker.falhar = false;
        assertEquals(2, relay.executarUmaVez());
        assertEquals(0, relay.executarUmaVez());
    }

    @Test
    @DisplayName("controle otimista: duas atualizações a partir da mesma leitura, a segunda perde")
    void versao() {
        criar.executar("k6", pedido);
        String id = db.repositorio.todos().getFirst().id();
        Pagamento leitura1 = db.repositorio.porId(id).orElseThrow();
        Pagamento leitura2 = db.repositorio.porId(id).orElseThrow();
        leitura1.marcarEnviado();
        db.executar(() -> { db.repositorio.atualizar(leitura1); return null; });
        leitura2.rejeitar("timeout");
        assertThrows(Portas.ConflitoDeVersao.class, () -> db.executar(() -> { db.repositorio.atualizar(leitura2); return null; }));
        assertEquals(Pagamento.Status.ENVIADO, db.repositorio.porId(id).orElseThrow().status());
    }

    @Test
    @DisplayName("a máquina de estados recusa transições inválidas")
    void transicoes() {
        var p = new Pagamento("p", "aurora", "c", 100, "d", "E2E", relogio.instant());
        assertThrows(Pagamento.TransicaoInvalida.class, p::liquidar);
        p.aprovar("r");
        p.marcarEnviado();
        p.liquidar();
        assertTrue(p.status().finalizado());
    }
}

package exemplos.saga;

import exemplos.saga.Falsos.BancosFalsos;
import exemplos.saga.Falsos.LedgerFalso;
import exemplos.saga.Falsos.RiscoFalso;
import exemplos.saga.Orquestrador.RepositorioDeSagas;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.Transferencia.Status;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrquestradorTest {

    final BancosFalsos bancos = new BancosFalsos();
    final RiscoFalso risco = new RiscoFalso();
    final LedgerFalso ledger = new LedgerFalso();
    final RepositorioDeSagas sagas = new RepositorioDeSagas();
    final Pedido pedido = new Pedido("t1", "aurora", "a", "borealis", "b", 1_000);

    OrquestradorTest() {
        bancos.saldos.put("aurora/a", 5_000L);
    }

    Orquestrador orquestrador() {
        return new Orquestrador(risco, bancos, ledger, sagas, 3);
    }

    /** O dinheiro não se cria nem some: a soma das contas é sempre a mesma. */
    long total() {
        return bancos.saldo("aurora", "a") + bancos.saldo("borealis", "b");
    }

    @Test
    @DisplayName("caminho feliz move o dinheiro e encerra a reserva")
    void feliz() {
        var e = orquestrador().iniciar(pedido);
        assertEquals(Status.CONCLUIDA, e.status);
        assertEquals(1_000, bancos.saldo("borealis", "b"));
        assertEquals(5_000, total());
        assertTrue(risco.reservasAbertas.isEmpty());
    }

    @Test
    @DisplayName("falha definitiva no crédito compensa débito e reserva")
    void compensa() {
        bancos.destinosRecusados.add("borealis/b");
        var e = orquestrador().iniciar(pedido);
        assertEquals(Status.COMPENSADA, e.status);
        assertEquals(5_000, bancos.saldo("aurora", "a"));
        assertTrue(risco.reservasAbertas.isEmpty());
    }

    @Test
    @DisplayName("saldo insuficiente no débito: só a reserva é compensada")
    void saldoInsuficiente() {
        var e = orquestrador().iniciar(new Pedido("t2", "aurora", "a", "borealis", "b", 9_000));
        assertEquals(Status.COMPENSADA, e.status);
        assertEquals(5_000, total());
    }

    @Test
    @DisplayName("queda em qualquer passo + retomada: nunca debita ou credita duas vezes")
    void quedaERetomada() {
        for (int passo = 0; passo < 5; passo++) {
            var b = new BancosFalsos();
            b.saldos.put("aurora/a", 5_000L);
            var repo = new RepositorioDeSagas();
            var o = new Orquestrador(new RiscoFalso(), b, new LedgerFalso(), repo, 3);
            o.cairDepoisDoPasso = passo;
            assertThrows(Orquestrador.QuedaDoProcesso.class, () -> o.iniciar(pedido));
            var e = new Orquestrador(new RiscoFalso(), b, new LedgerFalso(), repo, 3).retomar("t1");
            assertEquals(Status.CONCLUIDA, e.status);
            assertEquals(4_000, b.saldo("aurora", "a"));
            assertEquals(1_000, b.saldo("borealis", "b"));
        }
    }

    @Test
    @DisplayName("depois do pivô, falha não compensa: fica em andamento para retomar")
    void depoisDoPivo() {
        ledger.falhas.set(1_000);
        var e = orquestrador().iniciar(pedido);
        assertEquals(Status.EM_ANDAMENTO, e.status);
        assertEquals(1_000, bancos.saldo("borealis", "b"));
        assertEquals(1, sagas.inacabadas().size());
        ledger.falhas.set(0);
        assertEquals(Status.CONCLUIDA, orquestrador().retomar("t1").status);
    }
}

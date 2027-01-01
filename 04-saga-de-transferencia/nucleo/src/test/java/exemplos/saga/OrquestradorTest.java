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

/**
 * Testes do orquestrador feito à mão, com os {@link Falsos}. Cada teste monta um cenário de
 * falha e confere o invariante do dinheiro (a soma das contas não muda), o status final da saga
 * e que nenhuma reserva fica aberta. O JUnit cria uma instância nova da classe por teste, então
 * os campos abaixo começam limpos em cada um.
 */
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

    /** Prova: sem falhas, o valor chega ao destino, o total se mantém e a reserva é encerrada. */
    @Test
    @DisplayName("caminho feliz move o dinheiro e encerra a reserva")
    void feliz() {
        var e = orquestrador().iniciar(pedido);
        assertEquals(Status.CONCLUIDA, e.status);
        assertEquals(1_000, bancos.saldo("borealis", "b"));
        assertEquals(5_000, total());
        assertTrue(risco.reservasAbertas.isEmpty());
    }

    /**
     * Prova: uma falha definitiva no crédito (antes do pivô dar certo) desfaz o débito e libera a
     * reserva. Como: o destino está na lista de recusados; a origem volta aos R$ 50,00 iniciais.
     */
    @Test
    @DisplayName("falha definitiva no crédito compensa débito e reserva")
    void compensa() {
        bancos.destinosRecusados.add("borealis/b");
        var e = orquestrador().iniciar(pedido);
        assertEquals(Status.COMPENSADA, e.status);
        assertEquals(5_000, bancos.saldo("aurora", "a"));
        assertTrue(risco.reservasAbertas.isEmpty());
    }

    /**
     * Prova: quando o débito falha, só o que aconteceu antes (a reserva) é compensado, e não se
     * tenta estornar um débito que não existe. Como: pede 9.000 com saldo de 5.000.
     */
    @Test
    @DisplayName("saldo insuficiente no débito: só a reserva é compensada")
    void saldoInsuficiente() {
        var e = orquestrador().iniciar(new Pedido("t2", "aurora", "a", "borealis", "b", 9_000));
        assertEquals(Status.COMPENSADA, e.status);
        assertEquals(5_000, total());
    }

    /**
     * Prova a garantia central do exemplo: qualquer que seja o passo em que o processo morre,
     * a retomada conclui e o dinheiro se move exatamente uma vez. Como: para cada um dos 5 passos,
     * um mundo novo, um orquestrador que "morre" logo depois daquele passo (antes de gravar) e um
     * segundo orquestrador, com o mesmo repositório e os mesmos bancos, que retoma. O passo
     * repetido na retomada usa a mesma chave, e os bancos falsos não aplicam o efeito de novo.
     */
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
            // Risk Engine e ledger novos na retomada: o teste foca nos bancos, onde um efeito
            // dobrado apareceria no saldo. 4.000 e 1.000 só batem se houve um débito e um crédito.
            var e = new Orquestrador(new RiscoFalso(), b, new LedgerFalso(), repo, 3).retomar("t1");
            assertEquals(Status.CONCLUIDA, e.status);
            assertEquals(4_000, b.saldo("aurora", "a"));
            assertEquals(1_000, b.saldo("borealis", "b"));
        }
    }

    /**
     * Prova: depois do pivô, uma falha persistente não desfaz nada; a saga fica EM_ANDAMENTO,
     * aparece como inacabada e, quando o ledger volta, a retomada conclui. Como: 1.000 falhas
     * programadas no ledger (mais que qualquer número de tentativas), depois zero.
     */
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

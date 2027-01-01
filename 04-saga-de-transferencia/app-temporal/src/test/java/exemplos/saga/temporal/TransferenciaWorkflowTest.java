package exemplos.saga.temporal;

import exemplos.saga.Falsos;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.temporal.Contratos.Resultado;
import exemplos.saga.temporal.Contratos.TransferenciaWorkflow;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testa o workflow num servidor Temporal em memória. Não precisa de Docker: o
 * TestWorkflowEnvironment sobe um servidor de teste dentro do processo e "pula" as esperas
 * de retry, então backoffs de minutos passam em milissegundos.
 *
 * <p>Os testes usam o workflow e as atividades de verdade deste módulo e os {@code Falsos} do
 * núcleo no lugar dos bancos, da Risk Engine e do ledger. Cada teste ganha um servidor novo
 * ({@code @BeforeEach}) e o desliga no fim ({@code @AfterEach}).
 */
class TransferenciaWorkflowTest {

    TestWorkflowEnvironment ambiente;
    Falsos.BancosFalsos bancos;
    Falsos.RiscoFalso risco;
    Falsos.LedgerFalso ledger;

    /** Sobe o servidor em memória e um worker na fila, com a origem "aurora/a" em R$ 50,00. */
    @BeforeEach
    void subir() {
        ambiente = TestWorkflowEnvironment.newInstance();
        bancos = new Falsos.BancosFalsos();
        bancos.saldos.put("aurora/a", 5_000L);
        risco = new Falsos.RiscoFalso();
        ledger = new Falsos.LedgerFalso();
        Worker w = ambiente.newWorker(Contratos.FILA);
        w.registerWorkflowImplementationTypes(TransferenciaWorkflowImpl.class);
        w.registerActivitiesImplementations(new AtividadesImpl(risco, bancos, ledger));
        ambiente.start();
    }

    /** Desliga o servidor e o worker, para um teste não ver o estado do outro. */
    @AfterEach
    void descer() {
        ambiente.close();
    }

    /** Dispara o workflow de R$ 10,00 da "aurora/a" para "borealis/{contaDestino}" e espera o resultado. */
    Resultado transferir(String id, String contaDestino) {
        TransferenciaWorkflow wf = ambiente.getWorkflowClient().newWorkflowStub(TransferenciaWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(Contratos.FILA).setWorkflowId(id).build());
        return wf.transferir(new Pedido(id, "aurora", "a", "borealis", contaDestino, 1_000));
    }

    /**
     * Prova: falhas transitórias são repetidas pelo próprio Temporal, sem laço de retry no código.
     * Como: 3 falhas no crédito (a 4ª tentativa, a última permitida antes do pivô, dá certo) e
     * 5 no ledger (depois do pivô, tentativas ilimitadas); as esperas de segundos passam na hora.
     */
    @Test
    void caminhoFelizComFalhasTransitorias() {
        bancos.falhasNoCredito.set(3);
        ledger.falhas.set(5); // depois do pivô: repete até dar
        Resultado r = transferir("t1", "b");
        assertEquals("CONCLUIDA", r.status());
        assertEquals(4_000, bancos.saldo("aurora", "a"));
        assertEquals(1_000, bancos.saldo("borealis", "b"));
        assertTrue(risco.reservasAbertas.isEmpty());
    }

    /**
     * Prova: uma FalhaDefinitiva no crédito não é repetida (setDoNotRetry) e dispara as
     * compensações registradas. Como: destino recusado; a origem volta aos R$ 50,00 e a reserva
     * é liberada.
     */
    @Test
    void falhaDefinitivaCompensaSemRepetir() {
        bancos.destinosRecusados.add("borealis/b");
        Resultado r = transferir("t2", "b");
        assertEquals("COMPENSADA", r.status());
        assertEquals(5_000, bancos.saldo("aurora", "a"));
        assertTrue(risco.reservasAbertas.isEmpty());
    }
}

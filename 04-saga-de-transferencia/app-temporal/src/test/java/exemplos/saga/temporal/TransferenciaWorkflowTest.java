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
 */
class TransferenciaWorkflowTest {

    TestWorkflowEnvironment ambiente;
    Falsos.BancosFalsos bancos;
    Falsos.RiscoFalso risco;
    Falsos.LedgerFalso ledger;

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

    @AfterEach
    void descer() {
        ambiente.close();
    }

    Resultado transferir(String id, String contaDestino) {
        TransferenciaWorkflow wf = ambiente.getWorkflowClient().newWorkflowStub(TransferenciaWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(Contratos.FILA).setWorkflowId(id).build());
        return wf.transferir(new Pedido(id, "aurora", "a", "borealis", contaDestino, 1_000));
    }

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

    @Test
    void falhaDefinitivaCompensaSemRepetir() {
        bancos.destinosRecusados.add("borealis/b");
        Resultado r = transferir("t2", "b");
        assertEquals("COMPENSADA", r.status());
        assertEquals(5_000, bancos.saldo("aurora", "a"));
        assertTrue(risco.reservasAbertas.isEmpty());
    }
}

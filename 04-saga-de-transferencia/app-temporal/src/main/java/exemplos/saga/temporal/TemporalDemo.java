package exemplos.saga.temporal;

import exemplos.saga.Falsos;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.temporal.Contratos.Resultado;
import exemplos.saga.temporal.Contratos.TransferenciaWorkflow;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;

/**
 * Sobe um worker e dispara duas transferências contra o Temporal do docker-compose
 * (localhost:7233). A interface web em http://localhost:8233 mostra o histórico de cada
 * workflow, passo a passo, inclusive as tentativas que falharam.
 *
 * Experimente: rode, mate o processo no meio (Ctrl+C) e rode de novo. O workflow continua
 * de onde parou, porque o estado está no servidor e não na memória do worker.
 */
public final class TemporalDemo {

    public static void main(String[] args) {
        WorkflowServiceStubs servico = WorkflowServiceStubs.newLocalServiceStubs();
        WorkflowClient cliente = WorkflowClient.newInstance(servico);
        WorkerFactory fabrica = WorkerFactory.newInstance(cliente);

        var bancos = new Falsos.BancosFalsos();
        bancos.saldos.put("aurora/ana-001", 150_000L);
        bancos.falhasNoCredito.set(2); // o Temporal vai repetir sozinho
        bancos.destinosRecusados.add("cerrado/conta-encerrada");

        Worker worker = fabrica.newWorker(Contratos.FILA);
        worker.registerWorkflowImplementationTypes(TransferenciaWorkflowImpl.class);
        worker.registerActivitiesImplementations(new AtividadesImpl(new Falsos.RiscoFalso(), bancos, new Falsos.LedgerFalso()));
        fabrica.start();

        for (Pedido p : new Pedido[]{
                new Pedido("trf-" + System.currentTimeMillis(), "aurora", "ana-001", "borealis", "ana-101", 20_000),
                new Pedido("trf-" + (System.currentTimeMillis() + 1), "aurora", "ana-001", "cerrado", "conta-encerrada", 10_000)}) {
            TransferenciaWorkflow wf = cliente.newWorkflowStub(TransferenciaWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(Contratos.FILA).setWorkflowId(p.id()).build());
            Resultado r = wf.transferir(p);
            System.out.printf("%s -> %s %s%n   %s%n", p.id(), r.status(), r.motivo() == null ? "" : "(" + r.motivo() + ")", r.historico());
        }
        System.out.printf("saldo final de aurora/ana-001: %d centavos%n", bancos.saldo("aurora", "ana-001"));
        fabrica.shutdown();
        System.exit(0);
    }
}

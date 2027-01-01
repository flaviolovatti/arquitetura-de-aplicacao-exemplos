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
 *
 * <p>Atenção ao experimento: quem é durável é o workflow, não os {@link Falsos}. Ao rodar de
 * novo, os bancos falsos recomeçam zerados em memória; num sistema real eles seriam os bancos de
 * verdade, com o estado deles. E como as ids usam o relógio, a segunda execução também dispara
 * duas transferências novas, além de continuar a antiga.
 *
 * <p>Este arquivo faz dois papéis que, em produção, ficam em processos separados: o worker
 * (executa workflows e atividades) e o cliente (pede ao servidor para começar um workflow).
 */
public final class TemporalDemo {

    /** Monta o worker, dispara uma transferência que conclui e uma que é compensada. */
    public static void main(String[] args) {
        WorkflowServiceStubs servico = WorkflowServiceStubs.newLocalServiceStubs(); // conexão gRPC com localhost:7233
        WorkflowClient cliente = WorkflowClient.newInstance(servico);
        WorkerFactory fabrica = WorkerFactory.newInstance(cliente);

        var bancos = new Falsos.BancosFalsos();
        bancos.saldos.put("aurora/ana-001", 150_000L);
        bancos.falhasNoCredito.set(2); // o Temporal vai repetir sozinho
        bancos.destinosRecusados.add("cerrado/conta-encerrada");

        // O worker escuta a fila e sabe executar o workflow (pela classe: o Temporal cria uma
        // instância nova por execução) e as atividades (por instância: uma só para todas).
        Worker worker = fabrica.newWorker(Contratos.FILA);
        worker.registerWorkflowImplementationTypes(TransferenciaWorkflowImpl.class);
        worker.registerActivitiesImplementations(new AtividadesImpl(new Falsos.RiscoFalso(), bancos, new Falsos.LedgerFalso()));
        fabrica.start();

        // System.currentTimeMillis aqui é permitido: isto é código do cliente, não do workflow.
        for (Pedido p : new Pedido[]{
                new Pedido("trf-" + System.currentTimeMillis(), "aurora", "ana-001", "borealis", "ana-101", 20_000),
                new Pedido("trf-" + (System.currentTimeMillis() + 1), "aurora", "ana-001", "cerrado", "conta-encerrada", 10_000)}) {
            // A id do workflow é a id do pedido: o servidor recusa dois workflows abertos com a
            // mesma id, o que impede a mesma transferência de rodar duas vezes em paralelo.
            TransferenciaWorkflow wf = cliente.newWorkflowStub(TransferenciaWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(Contratos.FILA).setWorkflowId(p.id()).build());
            Resultado r = wf.transferir(p); // chamada síncrona: começa o workflow e espera o resultado
            System.out.printf("%s -> %s %s%n   %s%n", p.id(), r.status(), r.motivo() == null ? "" : "(" + r.motivo() + ")", r.historico());
        }
        System.out.printf("saldo final de aurora/ana-001: %d centavos%n", bancos.saldo("aurora", "ana-001"));
        fabrica.shutdown();
        System.exit(0); // encerra a JVM mesmo que threads do SDK ainda estejam descendo
    }
}

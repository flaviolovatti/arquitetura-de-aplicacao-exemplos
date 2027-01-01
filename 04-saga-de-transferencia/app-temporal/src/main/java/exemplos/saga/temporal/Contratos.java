package exemplos.saga.temporal;

import exemplos.saga.Transferencia.Pedido;
import io.temporal.activity.ActivityInterface;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

import java.util.List;

/** Os contratos do Temporal: a interface do workflow e a das atividades. */
public final class Contratos {
    private Contratos() {}

    public static final String FILA = "transferencias";

    public record Resultado(String status, String motivo, List<String> historico) {}

    /**
     * O workflow: a saga inteira, escrita como um método comum. O Temporal grava cada passo
     * no histórico do servidor; se o worker morrer, outro worker reexecuta o método e, ao
     * reencontrar os passos já feitos, usa os resultados gravados em vez de chamá-los de novo.
     * Por isso o código do workflow precisa ser determinístico: nada de Math.random,
     * System.currentTimeMillis, Thread.sleep ou I/O direto (use Workflow.* e atividades).
     */
    @WorkflowInterface
    public interface TransferenciaWorkflow {
        @WorkflowMethod
        Resultado transferir(Pedido pedido);

        /** Consulta o andamento sem interferir na execução. */
        @QueryMethod
        List<String> historico();
    }

    /**
     * As atividades: onde o mundo real acontece (chamadas ao conector, à Risk Engine, ao ledger).
     * Podem falhar, demorar e ser repetidas, por isso todas recebem a chave de idempotência.
     */
    @ActivityInterface
    public interface Atividades {
        String reservar(String chave, String banco, String conta, long centavos);

        void liberar(String chave, String idReserva);

        String debitar(String chave, String banco, String conta, long centavos);

        void estornar(String chave, String banco, String idOperacao);

        String creditar(String chave, String banco, String conta, long centavos);

        void lancar(String chave, String contaDebito, String contaCredito, long centavos);
    }
}

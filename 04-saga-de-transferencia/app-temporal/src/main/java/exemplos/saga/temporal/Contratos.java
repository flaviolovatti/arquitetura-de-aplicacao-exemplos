package exemplos.saga.temporal;

import exemplos.saga.Transferencia.Pedido;
import io.temporal.activity.ActivityInterface;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

import java.util.List;

/**
 * Os contratos do Temporal: a interface do workflow e a das atividades.
 *
 * <p>No Temporal, quem dispara um workflow (o cliente, em {@link TemporalDemo}) e quem o executa
 * (o worker) só se conhecem por estas interfaces e pelo nome da fila. As implementações ficam em
 * {@link TransferenciaWorkflowImpl} e {@link AtividadesImpl}. As anotações ({@code @WorkflowInterface},
 * {@code @ActivityInterface}...) dizem ao SDK do Temporal o papel de cada interface; ele gera os
 * "stubs" (objetos que parecem a interface, mas transformam cada chamada num pedido ao servidor).
 */
public final class Contratos {
    private Contratos() {}

    /**
     * A fila de tarefas ("task queue"). O servidor coloca ali as tarefas deste workflow e das suas
     * atividades, e todo worker que escuta "transferencias" pode pegá-las. É assim que outro worker
     * continua o trabalho de um que morreu.
     */
    public static final String FILA = "transferencias";

    /**
     * O que o workflow devolve: status final ("CONCLUIDA" ou "COMPENSADA"), o motivo da falha (ou
     * null) e o histórico dos passos. Vai serializado (JSON) para o histórico do servidor.
     */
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
        /** O ponto de entrada: começa a execução e, quando termina, devolve o resultado. */
        @WorkflowMethod
        Resultado transferir(Pedido pedido);

        /** Consulta o andamento sem interferir na execução. */
        @QueryMethod
        List<String> historico();
    }

    /**
     * As atividades: onde o mundo real acontece (chamadas ao conector, à Risk Engine, ao ledger).
     * Podem falhar, demorar e ser repetidas, por isso todas recebem a chave de idempotência.
     * São as mesmas operações das {@code Portas} do núcleo, agora vistas pelo Temporal.
     */
    @ActivityInterface
    public interface Atividades {
        /** Abre a reserva de saldo na Risk Engine; devolve o id da reserva. */
        String reservar(String chave, String banco, String conta, long centavos);

        /** Libera a reserva (compensação) ou a encerra (fim da transferência). */
        void liberar(String chave, String idReserva);

        /** Debita a origem; devolve o id da operação, que o estorno vai precisar. */
        String debitar(String chave, String banco, String conta, long centavos);

        /**
         * Estorna o débito feito com {@code chaveDoDebito} (compensação). Seguro mesmo se o débito
         * não aconteceu: aí não faz nada e anula a chave. Veja {@code Portas.Bancos#estornar}.
         */
        void estornar(String chave, String banco, String chaveDoDebito);

        /** Credita o destino: o pivô. */
        String creditar(String chave, String banco, String conta, long centavos);

        /**
         * Consulta pela chave se a operação aconteceu; devolve o id dela, ou null se não aconteceu
         * (e a chave fica anulada). null, e não Optional, porque o valor vai em JSON no histórico.
         */
        String consultar(String banco, String chave);

        /** Registra a transferência no ledger. */
        void lancar(String chave, String contaDebito, String contaCredito, long centavos);
    }
}

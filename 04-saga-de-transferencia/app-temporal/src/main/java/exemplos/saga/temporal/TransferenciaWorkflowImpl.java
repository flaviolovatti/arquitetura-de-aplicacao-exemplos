package exemplos.saga.temporal;

import exemplos.saga.Portas;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.temporal.Contratos.Atividades;
import exemplos.saga.temporal.Contratos.Resultado;
import exemplos.saga.temporal.Contratos.TransferenciaWorkflow;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Saga;
import io.temporal.workflow.Workflow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

// <regiao workflow>
/**
 * A saga de transferência no Temporal. Compare com {@code exemplos.saga.Orquestrador}: a regra
 * é a mesma, mas sumiram a gravação de estado, a retomada e o laço de retry. O Temporal faz as três.
 */
public class TransferenciaWorkflowImpl implements TransferenciaWorkflow {

    /** Passos antes do pivô: algumas tentativas; falha de negócio não é repetida. */
    private final Atividades antesDoPivo = Workflow.newActivityStub(Atividades.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(10))
            .setRetryOptions(RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofMillis(200))
                    .setBackoffCoefficient(2)
                    .setMaximumAttempts(4)
                    .setDoNotRetry(Portas.FalhaDefinitiva.class.getName())
                    .build())
            .build());

    /** Passos depois do pivô e compensações: repetem até dar, por até um dia. */
    private final Atividades paraFrente = Workflow.newActivityStub(Atividades.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(10))
            .setScheduleToCloseTimeout(Duration.ofDays(1))
            .setRetryOptions(RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofSeconds(1))
                    .setBackoffCoefficient(2)
                    .setMaximumInterval(Duration.ofMinutes(5))
                    .build())
            .build());

    private final List<String> historico = new ArrayList<>();

    @Override
    public Resultado transferir(Pedido p) {
        String id = Workflow.getInfo().getWorkflowId();
        Saga saga = new Saga(new Saga.Options.Builder().setParallelCompensation(false).build());
        String idReserva;
        try {
            idReserva = antesDoPivo.reservar(id + ":reservar", p.bancoOrigem(), p.contaOrigem(), p.centavos());
            saga.addCompensation(paraFrente::liberar, id + ":liberar", idReserva);
            historico.add("ok: reservar");

            String idDebito = antesDoPivo.debitar(id + ":debitar", p.bancoOrigem(), p.contaOrigem(), p.centavos());
            saga.addCompensation(paraFrente::estornar, id + ":estornar", p.bancoOrigem(), idDebito);
            historico.add("ok: debitar");

            antesDoPivo.creditar(id + ":creditar", p.bancoDestino(), p.contaDestino(), p.centavos()); // pivô
            historico.add("ok: creditar");
        } catch (ActivityFailure falha) {
            historico.add("falhou: " + falha.getCause().getMessage() + " -> compensando");
            saga.compensate(); // executa as compensações registradas, da última para a primeira
            historico.add("compensada");
            return new Resultado("COMPENSADA", falha.getCause().getMessage(), List.copyOf(historico));
        }

        // Depois do pivô: só para a frente. Se o ledger ficar fora do ar por horas, o workflow
        // simplesmente espera (sem ocupar thread) e continua quando ele voltar.
        paraFrente.lancar(id + ":lancar", p.bancoOrigem() + "/" + p.contaOrigem(), p.bancoDestino() + "/" + p.contaDestino(), p.centavos());
        historico.add("ok: lancar");
        paraFrente.liberar(id + ":encerrarReserva", idReserva);
        historico.add("ok: encerrarReserva");
        return new Resultado("CONCLUIDA", null, List.copyOf(historico));
    }

    @Override
    public List<String> historico() {
        return List.copyOf(historico);
    }
}
// </regiao workflow>

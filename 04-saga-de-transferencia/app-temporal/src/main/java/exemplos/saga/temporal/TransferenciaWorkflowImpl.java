package exemplos.saga.temporal;

import exemplos.saga.Portas;
import exemplos.saga.Transferencia.Pedido;
import exemplos.saga.temporal.Contratos.Atividades;
import exemplos.saga.temporal.Contratos.Resultado;
import exemplos.saga.temporal.Contratos.TransferenciaWorkflow;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Saga;
import io.temporal.workflow.Workflow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

// Papel deste arquivo: a mesma saga do Orquestrador do núcleo, escrita como workflow do Temporal.
// Chama as atividades de Contratos.Atividades (implementadas em AtividadesImpl) e é registrada no
// worker por TemporalDemo e pelo TransferenciaWorkflowTest.
//
// Como ler este código: cada chamada a antesDoPivo.xxx(...) ou paraFrente.xxx(...) NÃO executa a
// atividade aqui. Ela pede ao servidor "agende esta atividade" e espera o resultado. O servidor
// grava o pedido e o resultado no histórico. Se o worker morrer, outro worker roda transferir()
// de novo desde a primeira linha (replay); nas chamadas que já têm resultado no histórico, o stub
// devolve o resultado gravado na hora, sem chamar a atividade. Assim o método "volta" ao ponto em
// que estava, com as mesmas variáveis locais, e segue dali.

// <regiao workflow>
/**
 * A saga de transferência no Temporal. Compare com {@code exemplos.saga.Orquestrador}: a regra
 * é a mesma, mas sumiram a gravação de estado, a retomada e o laço de retry. O Temporal faz as três.
 */
public class TransferenciaWorkflowImpl implements TransferenciaWorkflow {

    /** Passos antes do pivô: algumas tentativas; falha de negócio não é repetida. */
    private final Atividades antesDoPivo = Workflow.newActivityStub(Atividades.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(10))    // cada tentativa tem até 10 s
            .setRetryOptions(RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofMillis(200))  // esperas: 200 ms, 400 ms, 800 ms
                    .setBackoffCoefficient(2)
                    .setMaximumAttempts(4)                       // 4 tentativas no total, depois ActivityFailure
                    // Compara com o nome da classe da exceção lançada na atividade.
                    // getName() de classe aninhada usa "$": exemplos.saga.Portas$FalhaDefinitiva.
                    .setDoNotRetry(Portas.FalhaDefinitiva.class.getName())
                    .build())
            .build());

    /** Passos depois do pivô e compensações: repetem até dar, por até um dia. */
    private final Atividades paraFrente = Workflow.newActivityStub(Atividades.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(10))
            .setScheduleToCloseTimeout(Duration.ofDays(1))         // somando todas as tentativas
            .setRetryOptions(RetryOptions.newBuilder()             // sem MaximumAttempts: ilimitado
                    .setInitialInterval(Duration.ofSeconds(1))
                    .setBackoffCoefficient(2)
                    .setMaximumInterval(Duration.ofMinutes(5))     // teto entre tentativas
                    .build())
            .build());

    // Um campo comum, sem persistência própria: no replay, o método roda de novo e adiciona as
    // mesmas linhas na mesma ordem. É o determinismo que garante que ele volta igual.
    private final List<String> historico = new ArrayList<>();

    @Override
    public Resultado transferir(Pedido p) {
        // A id do workflow (a do pedido) é a base das chaves: igual em toda tentativa e todo replay.
        String id = Workflow.getInfo().getWorkflowId();
        // Saga: utilitário do SDK que guarda uma pilha de compensações. Sem paralelismo, elas
        // rodam uma de cada vez, da última registrada para a primeira.
        Saga saga = new Saga(new Saga.Options.Builder().setParallelCompensation(false).build());
        String idReserva;
        try {
            idReserva = antesDoPivo.reservar(id + ":reservar", p.bancoOrigem(), p.contaOrigem(), p.centavos());
            // A liberação é registrada DEPOIS que a reserva deu certo, porque precisa do id da reserva.
            // As compensações usam o stub paraFrente, porque desfazer não pode desistir.
            saga.addCompensation(paraFrente::liberar, id + ":liberar", idReserva);
            historico.add("ok: reservar");

            // O estorno é registrado ANTES do débito. Se o débito der timeout depois de o banco ter
            // debitado, a atividade termina em falha e o workflow nunca recebe o id do débito;
            // registrando depois, a compensação nem existiria e o dinheiro ficaria debitado. Por
            // isso o estorno referencia o débito pela chave, não pelo id, e é seguro se o débito
            // não aconteceu (o banco não faz nada e anula a chave).
            saga.addCompensation(paraFrente::estornar, id + ":estornar", p.bancoOrigem(), id + ":debitar");
            antesDoPivo.debitar(id + ":debitar", p.bancoOrigem(), p.contaOrigem(), p.centavos());
            historico.add("ok: debitar");

            try {
                antesDoPivo.creditar(id + ":creditar", p.bancoDestino(), p.contaDestino(), p.centavos()); // pivô
                historico.add("ok: creditar");
            } catch (ActivityFailure falha) {
                // Recusa do banco é resposta clara: compensa. Qualquer outra coisa (tentativas
                // esgotadas, timeout) é ambígua: o crédito pode ter acontecido, e não tem desfazer.
                // Antes de compensar, pergunta ao banco pela chave; a consulta usa o stub
                // paraFrente, porque a dúvida precisa de uma resposta, não de uma desistência.
                if (recusaDoBanco(falha) || paraFrente.consultar(p.bancoDestino(), id + ":creditar") == null) throw falha;
                historico.add("ok: creditar (sem resposta; confirmado pela consulta pela chave)");
            }
        } catch (ActivityFailure falha) {
            // ActivityFailure chega quando a atividade desistiu: falha definitiva (não repetida) ou
            // as 4 tentativas esgotadas. A causa traz a exceção original da atividade.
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

    /** A atividade falhou com FalhaDefinitiva (o banco disse "não"), e não por falta de resposta. */
    private static boolean recusaDoBanco(ActivityFailure falha) {
        return falha.getCause() instanceof ApplicationFailure af && Portas.FalhaDefinitiva.class.getName().equals(af.getType());
    }

    @Override
    public List<String> historico() {
        // Chamado por uma consulta (@QueryMethod) enquanto o workflow roda; não pode mudar estado.
        return List.copyOf(historico);
    }
}
// </regiao workflow>

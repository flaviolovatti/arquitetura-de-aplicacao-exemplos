package exemplos.saga.temporal;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;
import exemplos.saga.temporal.Contratos.Atividades;

/**
 * As atividades só delegam para as portas do núcleo. Em produção, as portas seriam clientes
 * HTTP do conector (01), da Risk Engine (02) e do ledger (05); aqui, os falsos do núcleo.
 * Exceções lançadas aqui viram ApplicationFailure com o nome da classe como "tipo", que é o
 * que o setDoNotRetry do workflow compara.
 *
 * <p>Papel no exemplo: é a única parte do app-temporal que toca o mundo real. O workflow
 * ({@link TransferenciaWorkflowImpl}) nunca chama as portas direto; ele pede ao Temporal que
 * execute uma atividade, e o worker chama este objeto. Ao contrário do workflow, aqui pode tudo:
 * rede, relógio, aleatoriedade. O preço é que uma atividade pode rodar mais de uma vez (retry,
 * worker que morreu no meio), por isso cada método repassa a chave de idempotência.
 *
 * <p>Registrado no worker como uma instância só ({@code registerActivitiesImplementations}),
 * compartilhada por todas as execuções: não guarde estado de uma transferência em campos.
 */
public final class AtividadesImpl implements Atividades {

    private final Risco risco;
    private final Bancos bancos;
    private final Ledger ledger;

    /** Recebe as portas do núcleo que vão de fato executar o trabalho. */
    public AtividadesImpl(Risco risco, Bancos bancos, Ledger ledger) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
    }

    // Cada método é um tipo de atividade no Temporal (Reservar, Liberar, Debitar...): é o nome que
    // aparece na UI e nos logs ("activityType=Creditar, attempt=2").
    @Override public String reservar(String chave, String banco, String conta, long centavos) { return risco.reservar(chave, banco, conta, centavos); }
    @Override public void liberar(String chave, String idReserva) { risco.liberar(chave, idReserva); }
    @Override public String debitar(String chave, String banco, String conta, long centavos) { return bancos.debitar(chave, banco, conta, centavos); }
    @Override public void estornar(String chave, String banco, String chaveDoDebito) { bancos.estornar(chave, banco, chaveDoDebito); }
    @Override public String creditar(String chave, String banco, String conta, long centavos) { return bancos.creditar(chave, banco, conta, centavos); }
    @Override public String consultar(String banco, String chave) { return bancos.consultar(banco, chave).orElse(null); }
    @Override public void lancar(String chave, String d, String c, long centavos) { ledger.lancar(chave, d, c, centavos); }
}

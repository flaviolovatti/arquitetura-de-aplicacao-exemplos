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
 */
public final class AtividadesImpl implements Atividades {

    private final Risco risco;
    private final Bancos bancos;
    private final Ledger ledger;

    public AtividadesImpl(Risco risco, Bancos bancos, Ledger ledger) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
    }

    @Override public String reservar(String chave, String banco, String conta, long centavos) { return risco.reservar(chave, banco, conta, centavos); }
    @Override public void liberar(String chave, String idReserva) { risco.liberar(chave, idReserva); }
    @Override public String debitar(String chave, String banco, String conta, long centavos) { return bancos.debitar(chave, banco, conta, centavos); }
    @Override public void estornar(String chave, String banco, String idOperacao) { bancos.estornar(chave, banco, idOperacao); }
    @Override public String creditar(String chave, String banco, String conta, long centavos) { return bancos.creditar(chave, banco, conta, centavos); }
    @Override public void lancar(String chave, String d, String c, long centavos) { ledger.lancar(chave, d, c, centavos); }
}

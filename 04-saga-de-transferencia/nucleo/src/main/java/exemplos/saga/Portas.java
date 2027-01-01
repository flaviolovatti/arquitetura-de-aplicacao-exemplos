package exemplos.saga;

/**
 * O que a saga de transferência precisa do mundo lá fora. Todas as operações recebem uma
 * chave de idempotência: numa saga, qualquer passo pode ser executado mais de uma vez
 * (retry, processo que caiu e retomou), e o efeito tem que acontecer uma vez só.
 *
 * <p>As mesmas portas são usadas pelo orquestrador feito à mão (este módulo) e pelas
 * atividades do Temporal (módulo app-temporal). A regra de negócio não muda; muda quem
 * cuida do estado e das repetições.
 */
public final class Portas {
    private Portas() {}

    /** Falha de negócio: repetir não adianta (conta inexistente, saldo insuficiente). */
    public static final class FalhaDefinitiva extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public FalhaDefinitiva(String msg) {
            super(msg);
        }
    }

    /** Falha técnica: pode dar certo se tentar de novo (timeout, 503). */
    public static final class FalhaTransitoria extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public FalhaTransitoria(String msg) {
            super(msg);
        }
    }

    /** Reserva e liberação de saldo na Risk Engine (exemplo 02). */
    public interface Risco {
        String reservar(String chave, String banco, String conta, long centavos);

        void liberar(String chave, String idReserva);
    }

    /** Movimentação nos bancos, via conector (exemplo 01). */
    public interface Bancos {
        /** Debita a conta de origem. Devolve o id da operação no banco. */
        String debitar(String chave, String banco, String conta, long centavos);

        /** Devolve um débito já feito (estorno). */
        void estornar(String chave, String banco, String idOperacao);

        String creditar(String chave, String banco, String conta, long centavos);
    }

    /** Lançamento contábil no ledger (exemplo 05). */
    public interface Ledger {
        void lancar(String chave, String contaDebito, String contaCredito, long centavos);
    }
}

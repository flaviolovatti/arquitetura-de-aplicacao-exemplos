package exemplos.saga;

import java.util.Optional;

/**
 * O que a saga de transferência precisa do mundo lá fora. Todas as operações recebem uma
 * chave de idempotência: numa saga, qualquer passo pode ser executado mais de uma vez
 * (retry, processo que caiu e retomou), e o efeito tem que acontecer uma vez só.
 *
 * <p>As mesmas portas são usadas pelo orquestrador feito à mão (este módulo) e pelas
 * atividades do Temporal (módulo app-temporal). A regra de negócio não muda; muda quem
 * cuida do estado e das repetições.
 *
 * <p>"Porta" é o nome, na arquitetura hexagonal, para uma interface que o núcleo define e o
 * mundo externo implementa. Aqui quem implementa é {@link Falsos}; em produção seriam clientes
 * HTTP do conector (01), da Risk Engine (02) e do ledger (05).
 *
 * <p>A separação entre as duas falhas abaixo é o que permite ao orquestrador decidir sozinho:
 * transitória, repete; definitiva, compensa (ou, depois do pivô, espera e tenta de novo).
 */
public final class Portas {
    private Portas() {}

    /** Falha de negócio: repetir não adianta (conta inexistente, saldo insuficiente). */
    public static final class FalhaDefinitiva extends RuntimeException {
        private static final long serialVersionUID = 1L; // exceções são Serializable; o -Xlint:all pede o campo

        /** Cria a falha com a mensagem que vai para o histórico da saga. */
        public FalhaDefinitiva(String msg) {
            super(msg);
        }
    }

    /** Falha técnica: pode dar certo se tentar de novo (timeout, 503). */
    public static final class FalhaTransitoria extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** Cria a falha com a mensagem que vai para o histórico da saga. */
        public FalhaTransitoria(String msg) {
            super(msg);
        }
    }

    /**
     * Reserva e liberação de saldo na Risk Engine (exemplo 02). A reserva separa o valor antes de
     * qualquer dinheiro se mover, para que duas operações simultâneas não gastem o mesmo saldo.
     */
    public interface Risco {
        /** Abre uma reserva de {@code centavos} na conta. Devolve o id da reserva. */
        String reservar(String chave, String banco, String conta, long centavos);

        /** Libera a reserva: como compensação (desistência) ou como encerramento (terminou bem). */
        void liberar(String chave, String idReserva);
    }

    /** Movimentação nos bancos, via conector (exemplo 01). */
    public interface Bancos {
        /** Debita a conta de origem. Devolve o id da operação no banco. */
        String debitar(String chave, String banco, String conta, long centavos);

        /**
         * Estorna o débito feito com a chave {@code chaveDoDebito}. O débito é referenciado pela
         * chave, e não pelo id que o banco devolveu, porque esse id pode nunca ter chegado: se a
         * resposta do débito se perdeu (timeout), o orquestrador não sabe se houve débito, mas
         * sabe a chave que usou. Se não houver débito com essa chave, o estorno não faz nada e a
         * chave fica anulada: um débito atrasado que chegue depois com ela é recusado. É o mesmo
         * desenho do "estorno por referência à transação original" dos bancos e das redes de
         * cartão (a "reversal" da ISO 8583), usado justamente quando a resposta não chegou.
         */
        void estornar(String chave, String banco, String chaveDoDebito);

        /** Credita a conta de destino. Devolve o id da operação no banco. É o pivô da saga. */
        String creditar(String chave, String banco, String conta, long centavos);

        /**
         * Consulta pela chave se uma operação aconteceu, e devolve o id dela. Se não aconteceu, a
         * chave fica anulada (uma requisição atrasada com ela é recusada), para que o "não
         * aconteceu" desta resposta continue verdadeiro depois. Serve para resolver a falha ambígua
         * de um passo que não tem como ser desfeito, como o crédito (o pivô).
         */
        Optional<String> consultar(String banco, String chave);
    }

    /** Lançamento contábil no ledger (exemplo 05). */
    public interface Ledger {
        /** Registra a movimentação (de onde saiu, para onde foi, quanto) no livro contábil. */
        void lancar(String chave, String contaDebito, String contaCredito, long centavos);
    }
}

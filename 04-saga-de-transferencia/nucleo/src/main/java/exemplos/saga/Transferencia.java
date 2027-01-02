package exemplos.saga;

import java.util.ArrayList;
import java.util.List;

/**
 * Tipos da transferência: o pedido, o estado persistido da saga e o resultado.
 *
 * <p>O {@link Orquestrador} lê e grava o {@link Estado}; o {@code Pedido} também é a entrada do
 * workflow no app-temporal (o Temporal o serializa em JSON para guardar no histórico).
 */
public final class Transferencia {
    private Transferencia() {}

    /**
     * O que a Ana pediu: de qual conta, para qual conta, quanto (em centavos, para não ter erro
     * de arredondamento de ponto flutuante). O {@code id} é a identidade da saga e a base de todas
     * as chaves de idempotência dos passos. record: imutável, com getters {@code id()},
     * {@code centavos()}... gerados pelo compilador.
     */
    public record Pedido(String id, String bancoOrigem, String contaOrigem, String bancoDestino, String contaDestino, long centavos) {}

    /**
     * Onde a saga está. EM_ANDAMENTO e COMPENSANDO são intermediários (a saga será retomada);
     * CONCLUIDA, COMPENSADA e FALHOU são finais. FALHOU quer dizer que nem desfazer deu certo e
     * alguém precisa olhar.
     */
    public enum Status { EM_ANDAMENTO, COMPENSANDO, CONCLUIDA, COMPENSADA, FALHOU }

    // <regiao estado-da-saga>
    /**
     * O estado da saga, gravado depois de cada passo. É o que permite retomar depois de uma
     * queda: quem retoma lê este registro e sabe exatamente o que já foi feito e o que falta
     * (ou o que falta desfazer). Sem ele, uma queda no meio deixa dinheiro debitado e nunca
     * creditado, e ninguém sabe.
     */
    public static final class Estado {
        public final Pedido pedido;
        public Status status = Status.EM_ANDAMENTO;
        public int proximoPasso;               // índice do próximo passo a executar
        public String idReserva;               // preenchido = reserva aberta (a compensação libera)
        public boolean estornoPendente;        // true = o débito foi tentado (pode ter acontecido): a compensação estorna pela chave
        public String idCredito;
        public String motivoDaFalha;
        public final List<String> historico = new ArrayList<>();

        /** Estado inicial de uma saga nova: em andamento, no passo 0 (reservar). */
        public Estado(Pedido pedido) {
            this.pedido = pedido;
        }

        /** Chave de idempotência de um passo: a mesma em toda repetição daquele passo desta saga. */
        public String chave(String passo) {
            return pedido.id() + ":" + passo;
        }

        /** Cópia independente (inclusive do histórico), para o repositório não compartilhar objetos. */
        public Estado copia() {
            Estado e = new Estado(pedido);
            e.status = status;
            e.proximoPasso = proximoPasso;
            e.idReserva = idReserva;
            e.estornoPendente = estornoPendente;
            e.idCredito = idCredito;
            e.motivoDaFalha = motivoDaFalha;
            e.historico.addAll(historico);
            return e;
        }
    }
    // </regiao estado-da-saga>
}

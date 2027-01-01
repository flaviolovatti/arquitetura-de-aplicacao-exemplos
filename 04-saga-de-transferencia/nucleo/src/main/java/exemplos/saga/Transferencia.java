package exemplos.saga;

import java.util.ArrayList;
import java.util.List;

/** Tipos da transferência: o pedido, o estado persistido da saga e o resultado. */
public final class Transferencia {
    private Transferencia() {}

    public record Pedido(String id, String bancoOrigem, String contaOrigem, String bancoDestino, String contaDestino, long centavos) {}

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
        public String idReserva;
        public String idDebito;
        public String idCredito;
        public String motivoDaFalha;
        public final List<String> historico = new ArrayList<>();

        public Estado(Pedido pedido) {
            this.pedido = pedido;
        }

        /** Chave de idempotência de um passo: a mesma em toda repetição daquele passo desta saga. */
        public String chave(String passo) {
            return pedido.id() + ":" + passo;
        }

        public Estado copia() {
            Estado e = new Estado(pedido);
            e.status = status;
            e.proximoPasso = proximoPasso;
            e.idReserva = idReserva;
            e.idDebito = idDebito;
            e.idCredito = idCredito;
            e.motivoDaFalha = motivoDaFalha;
            e.historico.addAll(historico);
            return e;
        }
    }
    // </regiao estado-da-saga>
}

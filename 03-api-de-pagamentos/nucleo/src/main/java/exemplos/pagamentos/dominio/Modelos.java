package exemplos.pagamentos.dominio;

import java.time.Instant;
import java.util.Map;

/** Tipos de valor usados pelos casos de uso e pelas portas. */
public final class Modelos {
    private Modelos() {}

    /** O pedido que chega pela API. A chave de idempotência vem do cabeçalho Idempotency-Key. */
    public record PedidoDePagamento(String banco, String conta, long valorCentavos, String destino) {}

    /**
     * Evento publicado para os outros serviços (saga, ledger, notificações). Vai primeiro para
     * a tabela de outbox, na mesma transação do pagamento, e só depois para o broker.
     * O {@code id} é único: é por ele que o consumidor descarta duplicatas.
     */
    public record Evento(String id, String tipo, String pagamentoId, Map<String, Object> dados, Instant ocorridoEm) {}

    /**
     * O resultado que o banco informou, do jeito que chega do receptor de webhooks (exemplo 06):
     * a referência (EndToEndId) liga o aviso ao pagamento, e o status diz como ele terminou.
     */
    public record ResultadoDoBanco(String referencia, String status, String motivo) {}

    /** Resposta que volta para o cliente e fica guardada junto da chave de idempotência. */
    public record Resposta(int status, String pagamentoId, String estado, String detalhe) {}

    /** Decisão de risco, do jeito que a API de pagamentos precisa (uma tradução da resposta da Risk Engine). */
    public sealed interface DecisaoDeRisco {
        record Aprovada(String idReserva) implements DecisaoDeRisco {}
        record Negada(String motivo) implements DecisaoDeRisco {}
        record EmRevisao(String motivo) implements DecisaoDeRisco {}
    }
}

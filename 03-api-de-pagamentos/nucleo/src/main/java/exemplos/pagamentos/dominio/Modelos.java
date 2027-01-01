// Papel no exemplo: os tipos de valor que circulam entre o controller (app-spring), os casos de
// uso (CriarPagamento, RegistrarResultadoDoBanco) e as portas (Portas.java). Não têm regra: a
// regra do pagamento mora em Pagamento.java, e a de idempotência e outbox nos casos de uso.
package exemplos.pagamentos.dominio;

import java.time.Instant;
import java.util.Map;

/**
 * Tipos de valor usados pelos casos de uso e pelas portas.
 *
 * <p>Quase todos são {@code record}: uma classe imutável em que o Java gera sozinho o
 * construtor, os métodos de leitura ({@code pedido.banco()}), {@code equals}, {@code hashCode}
 * e {@code toString}. O {@code equals} por valor é o que deixa os testes compararem duas
 * {@link Resposta} com {@code assertEquals}, e o {@code toString} é o que aparece na saída da demo.
 */
public final class Modelos {
    private Modelos() {} // só agrupa tipos: ninguém cria um "Modelos"

    /**
     * O pedido que chega pela API. A chave de idempotência vem do cabeçalho Idempotency-Key, e
     * não daqui, porque ela identifica a tentativa do cliente, não o conteúdo do pagamento.
     * Dinheiro em centavos num {@code long}: R$ 120,00 é {@code 12_000}, sem erro de arredondamento.
     */
    public record PedidoDePagamento(String banco, String conta, long valorCentavos, String destino) {}

    /**
     * Evento publicado para os outros serviços (saga, ledger, notificações). Vai primeiro para
     * a tabela de outbox, na mesma transação do pagamento, e só depois para o broker.
     * O {@code id} é único ("PagamentoAprovado:pg-..."): é por ele que o consumidor descarta
     * duplicatas, já que o relay entrega pelo menos uma vez. Os {@code dados} são um mapa simples
     * para o núcleo não depender de biblioteca de JSON; quem serializa é o adaptador.
     */
    public record Evento(String id, String tipo, String pagamentoId, Map<String, Object> dados, Instant ocorridoEm) {}

    /**
     * O resultado que o banco informou, do jeito que chega do receptor de webhooks (exemplo 06):
     * a referência (EndToEndId) liga o aviso ao pagamento, e o status diz como ele terminou.
     * O status é texto, e não o enum {@code Pagamento.Status}, porque vem de fora e pode trazer
     * valores que não nos interessam (EM_PROCESSAMENTO); quem traduz e recusa é o caso de uso.
     */
    public record ResultadoDoBanco(String referencia, String status, String motivo) {}

    /**
     * Resposta que volta para o cliente e fica guardada junto da chave de idempotência. É
     * independente de HTTP (só o número do status): o controller do app-spring traduz para
     * {@code ResponseEntity}. Numa repetição, é esta resposta guardada que volta, igual à primeira.
     */
    public record Resposta(int status, String pagamentoId, String estado, String detalhe) {}

    /**
     * Decisão de risco, do jeito que a API de pagamentos precisa (uma tradução da resposta da Risk Engine).
     *
     * <p>{@code sealed}: só os três records abaixo podem implementar esta interface. O compilador
     * conhece todos os casos, então um {@code switch} sobre a decisão não precisa de
     * {@code default}, e esquecer um caso vira erro de compilação, não bug em produção.
     */
    public sealed interface DecisaoDeRisco {
        record Aprovada(String idReserva) implements DecisaoDeRisco {}
        record Negada(String motivo) implements DecisaoDeRisco {}
        record EmRevisao(String motivo) implements DecisaoDeRisco {}
    }
}

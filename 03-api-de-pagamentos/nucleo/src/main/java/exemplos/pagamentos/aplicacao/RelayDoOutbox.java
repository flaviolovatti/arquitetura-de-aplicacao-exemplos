package exemplos.pagamentos.aplicacao;

import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.Publicador;
import exemplos.pagamentos.dominio.Modelos.Evento;

// <regiao relay>
/**
 * Lê a outbox e publica no broker. Roda em laço (no Spring, um {@code @Scheduled}).
 *
 * <p>A garantia é "pelo menos uma vez": se o processo cair depois de publicar e antes de
 * marcar como publicado, o evento sai de novo no próximo ciclo. Por isso todo consumidor
 * precisa descartar duplicatas pelo id do evento (o exemplo 06 faz isso com uma inbox).
 * "Exatamente uma vez" ponta a ponta não existe de graça: o que existe é pelo menos uma vez
 * mais consumidor idempotente.
 *
 * <p>Se a publicação falhar, o relay para no evento que falhou e tenta de novo no próximo
 * ciclo, para não publicar o evento seguinte antes dele (a ordem por pagamento importa).
 *
 * <p>Alternativa de mercado: em vez de um relay que consulta a tabela, usar CDC (Debezium)
 * lendo o log de transações do Postgres. Menos carga no banco, mais uma peça para operar.
 */
public final class RelayDoOutbox {

    private final Outbox outbox;
    private final Publicador publicador;

    public RelayDoOutbox(Outbox outbox, Publicador publicador) {
        this.outbox = outbox;
        this.publicador = publicador;
    }

    /** Publica o que estiver pendente. Devolve quantos eventos saíram. */
    public int executarUmaVez() {
        int publicados = 0;
        for (Evento e : outbox.pendentes(100)) {
            try {
                publicador.publicar(e);
            } catch (RuntimeException falha) {
                break; // tenta de novo no próximo ciclo, a partir deste evento
            }
            outbox.marcarPublicado(e.id());
            publicados++;
        }
        return publicados;
    }
}
// </regiao relay>

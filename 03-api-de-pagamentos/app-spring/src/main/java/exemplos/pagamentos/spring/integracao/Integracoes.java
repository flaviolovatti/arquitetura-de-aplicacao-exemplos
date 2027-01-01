package exemplos.pagamentos.spring.integracao;

import exemplos.pagamentos.aplicacao.Portas.ClienteDeRisco;
import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.aplicacao.Portas.Publicador;
import exemplos.pagamentos.dominio.Modelos.DecisaoDeRisco;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.spring.persistencia.ParaJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Adaptadores de saída: Risk Engine por HTTP e publicadores de eventos. */
public final class Integracoes {
    private Integracoes() {}

    // <regiao cliente-risco>
    /**
     * Cliente da Risk Engine (exemplo 02) com {@link RestClient}, o cliente HTTP síncrono do
     * Spring 6.1+. Síncrono de propósito: com virtual threads, bloquear esperando a resposta
     * não custa uma thread de plataforma, e o código fica linear.
     *
     * <p>Se a Risk Engine não responder, a exceção sobe, o caso de uso libera a chave de
     * idempotência e o cliente recebe 500 e pode repetir. Não aprovamos "por via das dúvidas":
     * a decisão de falhar aberto ou fechado é da Risk Engine, não de quem a chama.
     */
    public record ClienteDeRiscoHttp(RestClient http) implements ClienteDeRisco, EncerradorDeReserva {
        record Motivo(String codigo, String descricao) {}
        record RespostaRisco(String id_transacao, String decisao, String id_reserva, List<Motivo> motivos) {}

        @Override
        public DecisaoDeRisco decidir(String idTransacao, String banco, String conta, long valor, String destino) {
            RespostaRisco r = http.post().uri("/v1/decisoes").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("id_transacao", idTransacao, "banco", banco, "conta", conta, "valor_centavos", valor, "destino", destino))
                    .retrieve().body(RespostaRisco.class);
            if (r == null) throw new IllegalStateException("Risk Engine respondeu sem corpo");
            String motivo = r.motivos() == null || r.motivos().isEmpty() ? "" : r.motivos().getFirst().codigo();
            return switch (r.decisao()) {
                case "APROVADA" -> new DecisaoDeRisco.Aprovada(r.id_reserva());
                case "NEGADA" -> new DecisaoDeRisco.Negada(motivo);
                default -> new DecisaoDeRisco.EmRevisao(motivo);
            };
        }

        /**
         * {@code POST /v1/reservas/{id}/encerrar}. O 404 da Risk Engine quer dizer "essa reserva não
         * existe mais": numa repetição, é o sinal de que o encerramento anterior deu certo, e não um erro.
         */
        @Override
        public void encerrar(String idReserva) {
            http.post().uri("/v1/reservas/{id}/encerrar", idReserva).retrieve()
                    .onStatus(s -> s.value() == 404, (pedido, resposta) -> { })
                    .toBodilessEntity();
        }
    }
    // </regiao cliente-risco>

    /** Envelope do evento, igual para todos os publicadores. */
    static String envelope(Evento e) {
        String dados = e.dados().containsKey("json") ? (String) e.dados().get("json") : ParaJson.de(e.dados());
        return "{\"id\":\"%s\",\"tipo\":\"%s\",\"pagamento_id\":\"%s\",\"ocorrido_em\":\"%s\",\"dados\":%s}"
                .formatted(e.id(), e.tipo(), e.pagamentoId(), e.ocorridoEm(), dados);
    }

    /** Publicador padrão: escreve no log. Bom para rodar sem Kafka e ver o relay trabalhando. */
    public static final class PublicadorNoLog implements Publicador {
        private static final Logger LOG = LoggerFactory.getLogger(PublicadorNoLog.class);

        @Override
        public void publicar(Evento e) {
            LOG.info("evento publicado: {}", envelope(e));
        }
    }

    // <regiao publicador-kafka>
    /**
     * Publicador Kafka/Redpanda. A chave da mensagem é o id do pagamento: o Kafka garante ordem
     * dentro de uma partição, e a mesma chave sempre cai na mesma partição, então os eventos de
     * um pagamento chegam em ordem. O envio espera a confirmação do broker ({@code get}) para o
     * relay só marcar como publicado o que o broker de fato guardou.
     */
    public record PublicadorKafka(KafkaTemplate<String, String> kafka, String topico) implements Publicador {
        @Override
        public void publicar(Evento e) {
            try {
                kafka.send(topico, e.pagamentoId(), envelope(e)).get(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ie);
            } catch (ExecutionException | TimeoutException falha) {
                throw new IllegalStateException("falha ao publicar " + e.id(), falha);
            }
        }
    }
    // </regiao publicador-kafka>
}

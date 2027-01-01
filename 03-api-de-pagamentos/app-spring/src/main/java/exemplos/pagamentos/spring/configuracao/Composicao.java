// Papel no exemplo: a "raiz de composição" do app-spring. Cria os adaptadores (Jdbc, Integracoes),
// os casos de uso do núcleo (CriarPagamento, RegistrarResultadoDoBanco, RelayDoOutbox) e o laço
// agendado do relay. O PagamentoController recebe daqui os casos de uso prontos.
package exemplos.pagamentos.spring.configuracao;

import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia;
import exemplos.pagamentos.aplicacao.Portas.ClienteDeRisco;
import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.Publicador;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.Portas.UnidadeDeTrabalho;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco;
import exemplos.pagamentos.aplicacao.RelayDoOutbox;
import exemplos.pagamentos.spring.integracao.Integracoes;
import exemplos.pagamentos.spring.persistencia.Jdbc;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;

/**
 * A composição: liga as portas do núcleo aos adaptadores Spring. É o único lugar que conhece
 * as duas pontas. Troque um bean aqui e o núcleo nem percebe.
 *
 * <p>Para quem nunca usou Spring: um <b>bean</b> é um objeto que o Spring cria e guarda. Cada
 * método {@code @Bean} diz como criar um; os parâmetros do método são outros beans, que o Spring
 * encontra pelo tipo e passa (injeção de dependência). {@code JdbcClient} e
 * {@code TransactionTemplate} não aparecem aqui porque o Spring Boot já os cria sozinho a partir do
 * {@code DataSource} do application.yml. {@code @Configuration} marca a classe como fonte de beans.
 */
@Configuration
public class Composicao {

    /** O relógio de verdade. Injetado como bean para um teste poder trocá-lo por um relógio fixo. */
    @Bean
    Clock relogio() {
        return Clock.systemUTC();
    }

    // As quatro portas de persistência, todas sobre o mesmo JdbcClient (o mesmo banco): é isso que
    // deixa pagamento, outbox e chave entrarem numa transação só.
    @Bean
    RepositorioDePagamentos repositorio(JdbcClient jdbc) {
        return new Jdbc.Pagamentos(jdbc);
    }

    @Bean
    ArmazemDeIdempotencia idempotencia(JdbcClient jdbc, Clock relogio) {
        // 30 s "em andamento" sem concluir = abandonada. Tem que ser bem maior que o tempo normal
        // de um pedido (timeout de 500 ms da Risk Engine + a transação), senão um pedido lento
        // perde a chave para a repetição e os dois processam ao mesmo tempo.
        return new Jdbc.Idempotencia(jdbc, relogio, Duration.ofSeconds(30));
    }

    @Bean
    Outbox outbox(JdbcClient jdbc, Clock relogio) {
        return new Jdbc.TabelaOutbox(jdbc, relogio);
    }

    @Bean
    UnidadeDeTrabalho transacao(TransactionTemplate template) {
        return new Jdbc.Transacao(template);
    }

    // @Value lê uma propriedade do application.yml e a converte no tipo do parâmetro ("500ms" vira Duration).
    @Bean
    ClienteDeRisco clienteDeRisco(@Value("${exemplos.risk-engine.url}") String url,
                                  @Value("${exemplos.risk-engine.timeout}") Duration timeout) {
        return riskEngine(url, timeout);
    }

    /** A mesma classe atende as duas portas; são dois beans para o teste poder trocar só um deles. */
    @Bean
    EncerradorDeReserva encerradorDeReserva(@Value("${exemplos.risk-engine.url}") String url,
                                            @Value("${exemplos.risk-engine.timeout}") Duration timeout) {
        return riskEngine(url, timeout);
    }

    /**
     * O RestClient com timeout de conexão e de leitura. Sem timeout, uma Risk Engine travada
     * prenderia cada pedido (e a chave de idempotência dele) por tempo indefinido.
     */
    private static Integracoes.ClienteDeRiscoHttp riskEngine(String url, Duration timeout) {
        var fabrica = new SimpleClientHttpRequestFactory();
        fabrica.setConnectTimeout(timeout);
        fabrica.setReadTimeout(timeout);
        return new Integracoes.ClienteDeRiscoHttp(RestClient.builder().baseUrl(url).requestFactory(fabrica).build());
    }

    // @Profile escolhe o bean pelo perfil ativo: sem o perfil "kafka", os eventos vão para o log;
    // com -Dspring-boot.run.profiles=kafka, para o Redpanda. Só um dos dois existe por vez.
    @Bean
    @Profile("!kafka")
    Publicador publicadorNoLog() {
        return new Integracoes.PublicadorNoLog();
    }

    @Bean
    @Profile("kafka") // o KafkaTemplate vem pronto do Spring Boot, configurado por spring.kafka.* no application.yml
    Publicador publicadorKafka(KafkaTemplate<String, String> kafka, @Value("${exemplos.outbox.topico}") String topico) {
        return new Integracoes.PublicadorKafka(kafka, topico);
    }

    /** O caso de uso do núcleo, montado com os adaptadores acima. É o que o controller chama. */
    @Bean
    CriarPagamento criarPagamento(ArmazemDeIdempotencia i, RepositorioDePagamentos r, Outbox o, UnidadeDeTrabalho t,
                                  ClienteDeRisco c, Clock relogio) {
        return new CriarPagamento(i, r, o, t, c, relogio);
    }

    /** O caso de uso do aviso do banco, com o mesmo repositório, outbox e transação. */
    @Bean
    RegistrarResultadoDoBanco registrarResultadoDoBanco(RepositorioDePagamentos r, Outbox o, UnidadeDeTrabalho t,
                                                        EncerradorDeReserva e, Clock relogio) {
        return new RegistrarResultadoDoBanco(r, o, t, e, relogio);
    }

    /** O relay do núcleo; quem o chama de tempos em tempos é o AgendadorDoRelay. */
    @Bean
    RelayDoOutbox relay(Outbox outbox, Publicador publicador) {
        return new RelayDoOutbox(outbox, publicador);
    }

    /** O laço do relay. fixedDelay (e não fixedRate): o próximo ciclo só começa quando o anterior termina. */
    @Bean
    AgendadorDoRelay agendadorDoRelay(RelayDoOutbox relay) {
        return new AgendadorDoRelay(relay);
    }

    /**
     * Existe só para carregar o {@code @Scheduled}: o RelayDoOutbox é do núcleo e não pode ter
     * anotação do Spring. Com {@code @EnableScheduling} (em PagamentosApplication), o Spring chama
     * {@code rodar} a cada {@code exemplos.outbox.intervalo-ms} (500 ms) depois do fim da anterior.
     */
    public static class AgendadorDoRelay {
        private final RelayDoOutbox relay;

        AgendadorDoRelay(RelayDoOutbox relay) {
            this.relay = relay;
        }

        /** Um ciclo do relay. Uma exceção aqui só é registrada no log; o próximo ciclo roda igual. */
        @Scheduled(fixedDelayString = "${exemplos.outbox.intervalo-ms}")
        public void rodar() {
            relay.executarUmaVez();
        }
    }
}

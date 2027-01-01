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
 */
@Configuration
public class Composicao {

    @Bean
    Clock relogio() {
        return Clock.systemUTC();
    }

    @Bean
    RepositorioDePagamentos repositorio(JdbcClient jdbc) {
        return new Jdbc.Pagamentos(jdbc);
    }

    @Bean
    ArmazemDeIdempotencia idempotencia(JdbcClient jdbc, Clock relogio) {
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

    @Bean
    ClienteDeRisco clienteDeRisco(@Value("${exemplos.risk-engine.url}") String url,
                                  @Value("${exemplos.risk-engine.timeout}") Duration timeout) {
        return riskEngine(url, timeout);
    }

    @Bean
    EncerradorDeReserva encerradorDeReserva(@Value("${exemplos.risk-engine.url}") String url,
                                            @Value("${exemplos.risk-engine.timeout}") Duration timeout) {
        return riskEngine(url, timeout);
    }

    private static Integracoes.ClienteDeRiscoHttp riskEngine(String url, Duration timeout) {
        var fabrica = new SimpleClientHttpRequestFactory();
        fabrica.setConnectTimeout(timeout);
        fabrica.setReadTimeout(timeout);
        return new Integracoes.ClienteDeRiscoHttp(RestClient.builder().baseUrl(url).requestFactory(fabrica).build());
    }

    @Bean
    @Profile("!kafka")
    Publicador publicadorNoLog() {
        return new Integracoes.PublicadorNoLog();
    }

    @Bean
    @Profile("kafka")
    Publicador publicadorKafka(KafkaTemplate<String, String> kafka, @Value("${exemplos.outbox.topico}") String topico) {
        return new Integracoes.PublicadorKafka(kafka, topico);
    }

    @Bean
    CriarPagamento criarPagamento(ArmazemDeIdempotencia i, RepositorioDePagamentos r, Outbox o, UnidadeDeTrabalho t,
                                  ClienteDeRisco c, Clock relogio) {
        return new CriarPagamento(i, r, o, t, c, relogio);
    }

    @Bean
    RegistrarResultadoDoBanco registrarResultadoDoBanco(RepositorioDePagamentos r, Outbox o, UnidadeDeTrabalho t,
                                                        EncerradorDeReserva e, Clock relogio) {
        return new RegistrarResultadoDoBanco(r, o, t, e, relogio);
    }

    @Bean
    RelayDoOutbox relay(Outbox outbox, Publicador publicador) {
        return new RelayDoOutbox(outbox, publicador);
    }

    /** O laço do relay. fixedDelay (e não fixedRate): o próximo ciclo só começa quando o anterior termina. */
    @Bean
    AgendadorDoRelay agendadorDoRelay(RelayDoOutbox relay) {
        return new AgendadorDoRelay(relay);
    }

    public static class AgendadorDoRelay {
        private final RelayDoOutbox relay;

        AgendadorDoRelay(RelayDoOutbox relay) {
            this.relay = relay;
        }

        @Scheduled(fixedDelayString = "${exemplos.outbox.intervalo-ms}")
        public void rodar() {
            relay.executarUmaVez();
        }
    }
}

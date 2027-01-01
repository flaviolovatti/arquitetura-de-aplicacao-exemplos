// Papel no exemplo: o ponto de partida do app-spring. Sobe o Spring Boot, que encontra sozinho as
// classes anotadas nos subpacotes (o controller em api, a Composicao em configuracao) e liga tudo.
package exemplos.pagamentos.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * API de pagamentos com Spring Boot.
 *
 * <p>Repare no tamanho deste módulo: só adaptadores. Toda a regra (idempotência, outbox,
 * máquina de estados) está no módulo {@code pagamentos-nucleo}, que não importa nada do
 * Spring e é testado sem subir contexto. O framework entra pela borda, como manda o
 * Ports &amp; Adapters do caderno.
 *
 * <p>Os subpacotes ({@code api}, {@code persistencia}, {@code integracao}, {@code configuracao})
 * são módulos do Spring Modulith; o teste {@code PagamentosSpringTest.modulosSemCiclos} verifica
 * que eles não têm ciclos nem acessam o interior uns dos outros.
 *
 * <p>{@code @SpringBootApplication} liga três coisas: configuração automática (o Boot cria um
 * {@code DataSource}, um {@code JdbcClient}, um {@code TransactionTemplate} e o Tomcat a partir do
 * {@code application.yml} e do que está no classpath), varredura de componentes a partir deste
 * pacote e esta classe como fonte de configuração. {@code @EnableScheduling} ativa os métodos
 * {@code @Scheduled}, como o laço do relay em {@code Composicao}.
 */
@SpringBootApplication
@EnableScheduling
public class PagamentosApplication {

    /** Sobe o servidor na porta 8084 (ver application.yml). */
    public static void main(String[] args) {
        SpringApplication.run(PagamentosApplication.class, args);
    }
}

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
 * são módulos do Spring Modulith; o teste {@code ModulosTest} verifica que eles não têm ciclos
 * nem acessam o interior uns dos outros.
 */
@SpringBootApplication
@EnableScheduling
public class PagamentosApplication {

    public static void main(String[] args) {
        SpringApplication.run(PagamentosApplication.class, args);
    }
}

package exemplos.risco.dominio;

import exemplos.risco.dominio.Tipos.ModoDeFalha;

import java.time.Duration;
import java.util.List;

/**
 * Uma política de risco versionada: as regras, o que fazer sem dado confiável e quanto tempo
 * se aceita esperar por uma leitura nova do banco.
 *
 * <p>A versão vai em todo registro de auditoria. Seis meses depois, quando alguém perguntar
 * "por que esta transação foi negada?", a resposta é "pela política v3, com o saldo lido às
 * 14:02:11", e não "pelo código que estava em produção naquele dia, seja lá qual fosse".
 */
public record Politica(
        String versao,
        List<Regra> regras,
        ModoDeFalha semDadoConfiavel,
        Duration idadeParaReler,
        Duration orcamentoDeLeitura) {

    /** A política padrão dos exemplos. */
    public static Politica padrao() {
        return new Politica("v1",
                List.of(
                        new Regra.LimitePorTransacao(500_000),           // R$ 5.000 por transação
                        new Regra.Velocidade(5, Duration.ofMinutes(1)),   // 5 transações por minuto
                        new Regra.DadoFresco(Duration.ofMinutes(15))),
                ModoDeFalha.REVISAO,
                Duration.ofMinutes(2),          // snapshot com mais de 2 min: tenta ler de novo
                Duration.ofMillis(300));        // mas espera no máximo 300 ms pela leitura nova
    }
}

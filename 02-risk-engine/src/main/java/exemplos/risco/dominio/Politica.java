// Papel no exemplo: a política de risco como um valor (record) com versão. O MotorDeRisco
// recebe duas delas, a principal e, opcionalmente, a desafiante (modo sombra); as regras vêm
// de Regra.java e o modo de falha de Tipos.ModoDeFalha. RiskEngineApp, a demo e os testes
// montam as políticas que usam.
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
 *
 * <p>Por ser só dados, a política pode ser comparada, guardada e, num exercício, carregada de
 * um arquivo sem recompilar nada.
 *
 * @param versao             identificador que vai para a auditoria ("v1", "v2-candidata")
 * @param regras             avaliadas em ordem; todas rodam, e uma reprovação vence uma dúvida
 * @param semDadoConfiavel   o que fazer quando não há saldo em que confiar
 * @param idadeParaReler     a partir de que idade o saldo guardado dispara uma leitura nova
 * @param orcamentoDeLeitura quanto tempo, no máximo, o pedido espera por essa leitura nova
 */
public record Politica(
        String versao,
        List<Regra> regras,
        ModoDeFalha semDadoConfiavel,
        Duration idadeParaReler,
        Duration orcamentoDeLeitura) {

    /**
     * A política padrão dos exemplos. Repare nas duas idades diferentes: com mais de 2 min a
     * Risk Engine tenta reler (barato, melhora o dado); com mais de 15 min a regra
     * {@code DadoFresco} manda para revisão (o dado já não serve para decidir sozinho).
     */
    public static Politica padrao() {
        return new Politica("v1",
                List.of(
                        new Regra.LimitePorTransacao(500_000),           // R$ 5.000 por transação (500_000 centavos; o _ só separa dígitos)
                        new Regra.Velocidade(5, Duration.ofMinutes(1)),   // 5 transações por minuto
                        new Regra.DadoFresco(Duration.ofMinutes(15))),   // saldo usado com mais de 15 min: revisão
                ModoDeFalha.REVISAO,
                Duration.ofMinutes(2),          // snapshot com mais de 2 min: tenta ler de novo
                Duration.ofMillis(300));        // mas espera no máximo 300 ms pela leitura nova
    }
}

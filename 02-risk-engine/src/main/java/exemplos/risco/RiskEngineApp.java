// Papel no exemplo: o ponto de entrada do serviço de verdade (porta 8083). Monta as peças
// (armazém e auditoria em memória, leitor via conector, MotorDeRisco com política padrão e uma
// desafiante em sombra) e sobe a API de adaptadores/Http. A demo (RiskEngineDemo) e os testes
// montam as mesmas peças de outro jeito, sem rede.
package exemplos.risco;

import exemplos.risco.adaptadores.EmMemoria;
import exemplos.risco.adaptadores.Http;
import exemplos.risco.aplicacao.MotorDeRisco;
import exemplos.risco.aplicacao.Reservas;
import exemplos.risco.dominio.Politica;
import exemplos.risco.dominio.Regra;
import exemplos.risco.dominio.Tipos.ModoDeFalha;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * Sobe a Risk Engine por HTTP.
 *
 * <pre>
 * java -cp 02-risk-engine/target/classes exemplos.risco.RiskEngineApp 8083 http://localhost:8082
 *
 * curl -X POST localhost:8083/v1/decisoes \
 *   -d '{"id_transacao":"tx-1","banco":"aurora","conta":"ana-001","valor_centavos":12000}'
 * </pre>
 *
 * Aqui está a "composição" (composition root): o único lugar que conhece todas as peças
 * concretas e as liga. Troque {@code EmMemoria.Armazem} por um armazém em Redis/Postgres e
 * nada mais muda.
 */
public final class RiskEngineApp {

    /** Argumentos opcionais: porta (padrão 8083) e URL do conector (padrão http://localhost:8082). */
    public static void main(String[] args) throws Exception {
        int porta = args.length > 0 ? Integer.parseInt(args[0]) : 8083;
        String urlConector = args.length > 1 ? args[1] : "http://localhost:8082";

        Clock relogio = Clock.systemUTC(); // em produção, o relógio de verdade; nos testes, um ajustável
        var armazem = new EmMemoria.Armazem();
        var auditoria = new EmMemoria.AuditoriaEmMemoria();
        var leitor = new Http.LeitorDeSaldoViaConector(urlConector);

        // A desafiante roda em modo sombra: decide junto, não tem efeito, e a auditoria mostra
        // onde ela teria decidido diferente. É assim que se muda uma política sem susto.
        var desafiante = new Politica("v2-candidata",
                List.of(new Regra.LimitePorTransacao(300_000), new Regra.Velocidade(3, Duration.ofMinutes(1)),
                        new Regra.DadoFresco(Duration.ofMinutes(5))),
                ModoDeFalha.FECHADA, Duration.ofMinutes(1), Duration.ofMillis(300));

        // O mesmo motor entra duas vezes no servidor: como AvaliadorDeRisco (decidir) e como
        // MotorDeRisco (encerrar reservas, que não faz parte da porta de decisão).
        var motor = new MotorDeRisco(Politica.padrao(), desafiante, armazem, leitor, new Reservas(relogio), auditoria, relogio);
        var srv = Http.servidor(porta, motor, motor, armazem, auditoria);
        srv.start(); // não bloqueia: o servidor roda em threads próprias e mantém o processo vivo
        System.out.printf("Risk Engine no ar em :%d (conector em %s)%n", porta, urlConector);
    }
}

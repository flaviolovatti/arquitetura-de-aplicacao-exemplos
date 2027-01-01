package exemplos.risco.dominio;

import exemplos.risco.dominio.Tipos.Motivo;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.time.Duration;
import java.time.Instant;

// <regiao regras>
/**
 * Uma regra de risco. As regras são DADOS (records), não classes com herança: uma política é
 * só uma lista de regras com parâmetros. Isso permite versionar a política, comparar duas
 * versões lado a lado (shadow mode) e, num passo seguinte, carregar as regras de configuração
 * sem recompilar.
 *
 * <p>Repare que não existe uma regra "saldo suficiente" aqui. A checagem de saldo não pode
 * ser uma regra como as outras: ela precisa ser atômica com a reserva do saldo, senão duas
 * transações simultâneas passam pela mesma checagem. Ela mora em {@code Reservas}.
 */
public sealed interface Regra {

    /** O que cada regra vê: o pedido, o snapshot usado e quantas transações a conta fez na janela. */
    record Contexto(PedidoDeDecisao pedido, SnapshotDeSaldo snapshot, Instant agora, int transacoesNaJanela) {}

    /** O resultado de uma regra. {@code Duvida} manda para revisão em vez de negar. */
    sealed interface Resultado {
        record Passou() implements Resultado {}
        record Reprovou(Motivo motivo) implements Resultado {}
        record Duvida(Motivo motivo) implements Resultado {}
    }

    Resultado avaliar(Contexto c);

    /** O snapshot não pode ser mais velho que {@code idadeMaxima}. */
    record DadoFresco(Duration idadeMaxima) implements Regra {
        public Resultado avaliar(Contexto c) {
            Duration idade = Duration.between(c.snapshot().lidoEm(), c.agora());
            return idade.compareTo(idadeMaxima) <= 0
                    ? new Resultado.Passou()
                    : new Resultado.Duvida(Motivo.de("DADO_VELHO", "saldo lido há %s (máximo %s)",
                            Tipos.idade(c.snapshot().lidoEm(), c.agora()), Tipos.duracao(idadeMaxima)));
        }
    }

    /** Nenhuma transação isolada acima de {@code maximoCentavos}. */
    record LimitePorTransacao(long maximoCentavos) implements Regra {
        public Resultado avaliar(Contexto c) {
            return c.pedido().valorCentavos() <= maximoCentavos
                    ? new Resultado.Passou()
                    : new Resultado.Reprovou(Motivo.de("LIMITE_POR_TRANSACAO", "%s acima do limite de %s",
                            Tipos.reais(c.pedido().valorCentavos()), Tipos.reais(maximoCentavos)));
        }
    }

    /** Velocidade: no máximo {@code maximo} transações por conta dentro de {@code janela}. Pega automação e ataque de conta tomada. */
    record Velocidade(int maximo, Duration janela) implements Regra {
        public Resultado avaliar(Contexto c) {
            return c.transacoesNaJanela() < maximo
                    ? new Resultado.Passou()
                    : new Resultado.Duvida(Motivo.de("VELOCIDADE", "%d transações em %d s (máximo %d)",
                            c.transacoesNaJanela(), janela.toSeconds(), maximo));
        }
    }

    /** Valores acima do limite vão para revisão humana mesmo com saldo. */
    record RevisaoAcimaDe(long centavos) implements Regra {
        public Resultado avaliar(Contexto c) {
            return c.pedido().valorCentavos() <= centavos
                    ? new Resultado.Passou()
                    : new Resultado.Duvida(Motivo.de("VALOR_ALTO", "%s pede revisão (acima de %s)",
                            Tipos.reais(c.pedido().valorCentavos()), Tipos.reais(centavos)));
        }
    }
}
// </regiao regras>

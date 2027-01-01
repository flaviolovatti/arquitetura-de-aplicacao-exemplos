package exemplos.risco.dominio;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Os tipos de dados da Risk Engine, todos imutáveis (records).
 *
 * <p>Ficam juntos neste arquivo porque são pequenos e só fazem sentido em conjunto. O
 * domínio não conhece HTTP, JSON nem banco de dados: recebe e devolve estes valores.
 */
public final class Tipos {
    private Tipos() {}

    /**
     * O saldo de uma conta como o conector leu, no instante {@code lidoEm}. É um fato do
     * passado: quanto mais velho, menos confiável. A Risk Engine nunca trata um snapshot como
     * "o saldo", e sim como "o saldo naquele momento".
     */
    public record SnapshotDeSaldo(String idEvento, String banco, String conta, long disponivelCentavos, Instant lidoEm) {
        public SnapshotDeSaldo {
            Objects.requireNonNull(banco);
            Objects.requireNonNull(conta);
            Objects.requireNonNull(lidoEm);
        }

        public String chaveDaConta() {
            return banco + "/" + conta;
        }
    }

    /**
     * O pedido de decisão: "esta conta pode gastar este valor agora?". O {@code idTransacao}
     * é a chave de idempotência: pedir duas vezes a decisão da mesma transação devolve a
     * mesma decisão e não reserva o saldo duas vezes.
     */
    public record PedidoDeDecisao(String idTransacao, String banco, String conta, long valorCentavos, String destino) {
        public PedidoDeDecisao {
            if (valorCentavos <= 0) throw new IllegalArgumentException("valor deve ser positivo");
            Objects.requireNonNull(idTransacao);
        }

        public String chaveDaConta() {
            return banco + "/" + conta;
        }
    }

    /**
     * O porquê de uma decisão. O código é estável (o cliente programa em cima dele) e a
     * descrição é para gente. Decisão de risco sem motivo não se audita nem se explica ao
     * cliente, e em muitos mercados isso é exigência regulatória.
     */
    public record Motivo(String codigo, String descricao) {
        public static Motivo de(String codigo, String formato, Object... args) {
            return new Motivo(codigo, formato.formatted(args));
        }
    }

    /** O que a política faz quando não há dado confiável para decidir. */
    public enum ModoDeFalha {
        /** Nega: protege o dinheiro, piora a experiência. Padrão para valores altos. */
        FECHADA,
        /** Aprova: protege a experiência, aceita o risco. Só para valores baixos e clientes conhecidos. */
        ABERTA,
        /** Manda para análise: nem aprova nem nega na hora. */
        REVISAO
    }

    /** Uma reserva de saldo: dinheiro que já foi prometido a uma transação aprovada. */
    public record Reserva(String id, String chaveDaConta, String idTransacao, long centavos, Instant criadaEm) {}

    /** O registro de auditoria: tudo o que foi preciso para chegar à decisão, para reproduzi-la depois. */
    public record RegistroDeDecisao(
            PedidoDeDecisao pedido,
            Decisao decisao,
            String versaoPolitica,
            Instant decididaEm,
            Instant snapshotLidoEm,
            long saldoConsideradoCentavos,
            Decisao decisaoDesafiante,
            long duracaoMicros) {

        /** Verdadeiro quando a política desafiante (shadow) teria decidido diferente. */
        public boolean divergiu() {
            return decisaoDesafiante != null && decisaoDesafiante.getClass() != decisao.getClass();
        }
    }

    /** Idade de um snapshot em texto curto ("40 s", "12 min"). */
    public static String idade(Instant lidoEm, Instant agora) {
        return duracao(java.time.Duration.between(lidoEm, agora));
    }

    public static String duracao(java.time.Duration d) {
        long s = d.toSeconds();
        return s < 120 ? s + " s" : (s / 60) + " min";
    }

    /** Formata centavos como "R$ 1.234,56". */
    public static String reais(long centavos) {
        String inteiro = "%,d".formatted(Math.abs(centavos) / 100).replace(',', '.');
        return "%sR$ %s,%02d".formatted(centavos < 0 ? "-" : "", inteiro, Math.abs(centavos % 100));
    }

    static List<Motivo> lista(Motivo... m) {
        return List.of(m);
    }
}

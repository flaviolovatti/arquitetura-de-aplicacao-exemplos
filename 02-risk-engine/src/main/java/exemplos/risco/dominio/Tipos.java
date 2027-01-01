// Papel no exemplo: os valores que circulam pela Risk Engine (saldo lido, pedido de decisão,
// motivo, reserva, registro de auditoria) e a formatação de dinheiro e de tempo. Tudo aqui é
// domínio puro: Regra, Decisao e Politica usam estes tipos; a camada aplicacao/ (MotorDeRisco,
// Reservas) os combina; os adaptadores (Http, Json, EmMemoria) só os convertem de e para o
// mundo de fora.
package exemplos.risco.dominio;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Os tipos de dados da Risk Engine, todos imutáveis (records).
 *
 * <p>Um {@code record} é uma classe de dados em uma linha: o Java gera o construtor, os
 * métodos de acesso ({@code banco()}, {@code conta()}...), {@code equals}, {@code hashCode} e
 * {@code toString}, e todos os campos são {@code final}. Imutável quer dizer que, uma vez
 * criado, o valor não muda: dá para passar entre threads sem trava.
 *
 * <p>Ficam juntos neste arquivo porque são pequenos e só fazem sentido em conjunto. O
 * domínio não conhece HTTP, JSON nem banco de dados: recebe e devolve estes valores.
 */
public final class Tipos {
    // Construtor privado: a classe só agrupa tipos e funções estáticas, ninguém a instancia.
    private Tipos() {}

    /**
     * O saldo de uma conta como o conector leu, no instante {@code lidoEm}. É um fato do
     * passado: quanto mais velho, menos confiável. A Risk Engine nunca trata um snapshot como
     * "o saldo", e sim como "o saldo naquele momento".
     *
     * <p>Chega pela ingestão ({@code POST /v1/ingestao/saldos}, contrato {@code SaldoLido}) ou
     * por uma leitura direta no conector, quando o guardado está velho. É o {@code lidoEm} que
     * decide se um snapshot substitui o guardado (ver {@code EmMemoria.Armazem}).
     */
    public record SnapshotDeSaldo(String idEvento, String banco, String conta, long disponivelCentavos, Instant lidoEm) {
        // Construtor compacto (sem lista de parâmetros): roda antes de os campos serem
        // atribuídos e serve para validar. Sem banco, conta ou data, o snapshot não pode ser
        // comparado nem guardado, então nem chega a existir.
        public SnapshotDeSaldo {
            Objects.requireNonNull(banco);
            Objects.requireNonNull(conta);
            Objects.requireNonNull(lidoEm);
        }

        /** A chave da conta em todos os mapas: "banco/conta" (o mesmo número de conta pode existir em dois bancos). */
        public String chaveDaConta() {
            return banco + "/" + conta;
        }
    }

    /**
     * O pedido de decisão: "esta conta pode gastar este valor agora?". O {@code idTransacao}
     * é a chave de idempotência: pedir duas vezes a decisão da mesma transação devolve a
     * mesma decisão e não reserva o saldo duas vezes.
     *
     * <p>Quem pede é a API de pagamentos (exemplo 03), que deriva o {@code idTransacao} da
     * Idempotency-Key do app. O valor vem em centavos ({@code long}): dinheiro nunca é
     * {@code double}, porque em ponto flutuante 0,1 + 0,2 não dá exatamente 0,3.
     */
    public record PedidoDeDecisao(String idTransacao, String banco, String conta, long valorCentavos, String destino) {
        // Valida na entrada: se o objeto existe, o pedido é válido. O IllegalArgumentException
        // e o NullPointerException lançados aqui viram 400 na API HTTP (ver Http.tratar).
        public PedidoDeDecisao {
            if (valorCentavos <= 0) throw new IllegalArgumentException("valor deve ser positivo");
            Objects.requireNonNull(idTransacao);
        }

        /** Mesma chave "banco/conta" do snapshot: é por ela que se acham o saldo e as reservas da conta. */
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
        /** Atalho que monta a descrição com {@code String.formatted} (o mesmo que {@code String.format}). */
        public static Motivo de(String codigo, String formato, Object... args) {
            return new Motivo(codigo, formato.formatted(args));
        }
    }

    /**
     * O que a política faz quando não há dado confiável para decidir: nenhum saldo guardado e
     * a leitura no banco não respondeu dentro do orçamento. Fica na política, e não num
     * {@code catch}, porque é decisão de negócio: quanto custa errar para cada lado.
     */
    public enum ModoDeFalha {
        /** Nega: protege o dinheiro, piora a experiência. Padrão para valores altos. */
        FECHADA,
        /** Aprova (sem reserva): protege a experiência, aceita o risco. Só para valores baixos e clientes conhecidos. */
        ABERTA,
        /** Manda para análise: nem aprova nem nega na hora. */
        REVISAO
    }

    /**
     * Uma reserva de saldo: dinheiro que já foi prometido a uma transação aprovada e que o
     * banco ainda não debitou. Fica aberta até a API de pagamentos avisar que o pagamento
     * liquidou ou falhou (ver {@code Reservas.encerrar}).
     */
    public record Reserva(String id, String chaveDaConta, String idTransacao, long centavos, Instant criadaEm) {}

    /**
     * O registro de auditoria: tudo o que foi preciso para chegar à decisão, para reproduzi-la depois.
     * {@code snapshotLidoEm} fica {@code null} quando não havia saldo; {@code decisaoDesafiante}
     * fica {@code null} quando não há política em modo sombra.
     */
    public record RegistroDeDecisao(
            PedidoDeDecisao pedido,
            Decisao decisao,
            String versaoPolitica,
            Instant decididaEm,
            Instant snapshotLidoEm,
            long saldoConsideradoCentavos,
            Decisao decisaoDesafiante,
            long duracaoMicros) {

        /**
         * Verdadeiro quando a política desafiante (shadow) teria decidido diferente. Compara só
         * o tipo da decisão (Aprovada, Negada ou EmRevisao), não os motivos nem o id da
         * reserva, que a sombra nunca cria.
         */
        public boolean divergiu() {
            return decisaoDesafiante != null && decisaoDesafiante.getClass() != decisao.getClass();
        }
    }

    /** Idade de um snapshot em texto curto ("40 s", "12 min"). */
    public static String idade(Instant lidoEm, Instant agora) {
        return duracao(java.time.Duration.between(lidoEm, agora));
    }

    /** Duração em texto curto: segundos abaixo de 2 min, depois minutos inteiros (arredondados para baixo). */
    public static String duracao(java.time.Duration d) {
        long s = d.toSeconds();
        return s < 120 ? s + " s" : (s / 60) + " min";
    }

    /**
     * Formata centavos como "R$ 1.234,56". É o único lugar em que dinheiro vira texto: dentro
     * do sistema ele é sempre um {@code long} de centavos.
     */
    public static String reais(long centavos) {
        // "%,d" separa milhares conforme a localidade da JVM (vírgula em inglês, ponto em
        // português); o replace garante o ponto brasileiro nos dois casos.
        String inteiro = "%,d".formatted(Math.abs(centavos) / 100).replace(',', '.');
        return "%sR$ %s,%02d".formatted(centavos < 0 ? "-" : "", inteiro, Math.abs(centavos % 100));
    }

    /** Atalho para uma lista imutável de motivos (uso interno do pacote). */
    static List<Motivo> lista(Motivo... m) {
        return List.of(m);
    }
}

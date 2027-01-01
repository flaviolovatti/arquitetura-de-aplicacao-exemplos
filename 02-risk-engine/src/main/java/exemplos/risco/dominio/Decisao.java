// Papel no exemplo: o resultado de uma decisão de risco, com as três formas possíveis. O
// MotorDeRisco (e o MotorIngenuo) devolvem uma Decisao; Http.paraJson a converte no JSON do
// contrato 4.2 da especificação; a auditoria (Tipos.RegistroDeDecisao) guarda a principal e
// a da política desafiante.
package exemplos.risco.dominio;

import exemplos.risco.dominio.Tipos.Motivo;

import java.util.List;

// <regiao decisao>
/**
 * O resultado de uma avaliação. É uma interface selada (sealed): só existem estas três
 * decisões, e o compilador obriga todo {@code switch} sobre uma {@code Decisao} a tratar as
 * três. Se amanhã surgir uma quarta ("aprovada com limite reduzido"), todo lugar que decide
 * algo a partir da decisão deixa de compilar até ser revisto. É o tipo trabalhando por você.
 */
public sealed interface Decisao {

    /** A transação a que esta decisão responde (a chave de idempotência). */
    String idTransacao();

    /** Por que se decidiu assim; cada motivo tem um código estável e uma descrição. */
    List<Motivo> motivos();

    /**
     * Aprovada, com o id da reserva que segura o saldo até o pagamento ser liquidado ou desfeito.
     * O {@code idReserva} é {@code null} em dois casos: na decisão da sombra (que nunca reserva)
     * e no modo de falha ABERTA (aprovou sem saber o saldo, logo não havia o que reservar).
     */
    record Aprovada(String idTransacao, String idReserva, List<Motivo> motivos) implements Decisao {}

    /** Negada: o pagamento não deve seguir. */
    record Negada(String idTransacao, List<Motivo> motivos) implements Decisao {}

    /** Em revisão: não há como decidir com segurança agora (dado ausente, velho, ou regra pediu análise). */
    record EmRevisao(String idTransacao, List<Motivo> motivos) implements Decisao {}

    /** Nome curto, para logs e JSON. */
    default String nome() {
        // switch com padrões de tipo: "case Aprovada a" testa o tipo e já dá a variável.
        // Como Decisao é selada, os três casos cobrem tudo e não há default.
        return switch (this) {
            case Aprovada a -> "APROVADA";
            case Negada n -> "NEGADA";
            case EmRevisao r -> "EM_REVISAO";
        };
    }
}
// </regiao decisao>

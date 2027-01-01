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

    String idTransacao();

    List<Motivo> motivos();

    /** Aprovada, com o id da reserva que segura o saldo até o pagamento ser liquidado ou desfeito. */
    record Aprovada(String idTransacao, String idReserva, List<Motivo> motivos) implements Decisao {}

    /** Negada: o pagamento não deve seguir. */
    record Negada(String idTransacao, List<Motivo> motivos) implements Decisao {}

    /** Em revisão: não há como decidir com segurança agora (dado ausente, velho, ou regra pediu análise). */
    record EmRevisao(String idTransacao, List<Motivo> motivos) implements Decisao {}

    /** Nome curto, para logs e JSON. */
    default String nome() {
        return switch (this) {
            case Aprovada a -> "APROVADA";
            case Negada n -> "NEGADA";
            case EmRevisao r -> "EM_REVISAO";
        };
    }
}
// </regiao decisao>

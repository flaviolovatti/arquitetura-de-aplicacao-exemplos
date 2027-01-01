// Papel no exemplo: o segundo caso de uso, o fim da vida do pagamento. Chamado pelo
// PagamentoController (POST /v1/pagamentos/resultados) quando o receptor de webhooks (exemplo 06)
// repassa o aviso do banco; usa as mesmas portas de CriarPagamento e ainda o EncerradorDeReserva,
// que fala com a Risk Engine (exemplo 02). O evento que ele grava sai pelo RelayDoOutbox.
package exemplos.pagamentos.aplicacao;

import exemplos.pagamentos.aplicacao.Portas.ConflitoDeVersao;
import exemplos.pagamentos.aplicacao.Portas.EncerradorDeReserva;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.Portas.UnidadeDeTrabalho;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.ResultadoDoBanco;
import exemplos.pagamentos.dominio.Pagamento;
import exemplos.pagamentos.dominio.Pagamento.Status;
import exemplos.pagamentos.dominio.Pagamento.TransicaoInvalida;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;

/**
 * Caso de uso: o banco avisou como o pagamento terminou (LIQUIDADO ou REJEITADO), e a
 * plataforma precisa refletir isso no pagamento e na Risk Engine.
 *
 * <p>Quem chama é o receptor de webhooks (exemplo 06), que entrega <b>pelo menos uma vez</b>.
 * Por isso tudo aqui é seguro de repetir:
 * <ul>
 *   <li>o pagamento muda de estado e o evento vai para a outbox <b>na mesma transação</b>, como
 *       em {@link CriarPagamento}; um aviso repetido encontra o pagamento já no estado final e
 *       não grava nada de novo;</li>
 *   <li>a reserva é encerrada na Risk Engine <b>depois do commit</b>, nunca dentro da transação,
 *       e de novo a cada repetição. Se o processo cair entre o commit e a chamada, a próxima
 *       entrega do webhook termina o trabalho. Encerrar duas vezes é inofensivo;</li>
 *   <li>se a Risk Engine não responder, o resultado diz que a reserva ficou pendente, a API
 *       responde 503 e o receptor repete. O status do pagamento já está certo.</li>
 * </ul>
 */
public final class RegistrarResultadoDoBanco {

    /**
     * O que aconteceu, para o adaptador HTTP traduzir em status. O núcleo não fala HTTP; cada
     * caso diz, no comentário, qual status o PagamentoController usa e se vale repetir.
     * {@code sealed}: o switch do controller trata os seis sem {@code default}.
     */
    public sealed interface Resultado {
        /** O pagamento mudou de estado agora, e a reserva foi encerrada. 200. */
        record Aplicado(String pagamentoId, String status) implements Resultado {}
        /** O pagamento já estava neste estado (aviso repetido); a reserva foi encerrada de novo, por garantia. 200. */
        record JaAplicado(String pagamentoId, String status) implements Resultado {}
        /**
         * Nenhum pagamento com esta referência. 404: o receptor trata como definitivo e manda
         * direto para a DLQ (fila de mensagens com problema), para alguém olhar.
         */
        record NaoEncontrado(String referencia) implements Resultado {}
        /** O aviso contradiz o estado (LIQUIDADO de um pagamento negado, REJEITADO depois de liquidado). 409: alguém precisa olhar. */
        record Conflito(String pagamentoId, String detalhe) implements Resultado {}
        /** O aviso não serve para mudar o pagamento. 400. */
        record Invalido(String detalhe) implements Resultado {}
        /** O status foi gravado, mas a Risk Engine não confirmou o encerramento da reserva. 503: repetir termina o trabalho. */
        record ReservaPendente(String pagamentoId, String status, String detalhe) implements Resultado {}
    }

    /**
     * Quantas vezes relê e tenta de novo quando outra operação gravou o mesmo pagamento no meio.
     * Conflito aqui é raro (dois avisos do mesmo pagamento ao mesmo tempo), então 3 basta; se
     * esgotar, a exceção sobe, a API responde 500 e o receptor repete mais tarde.
     */
    private static final int TENTATIVAS_POR_CONFLITO = 3;

    private final RepositorioDePagamentos repositorio;
    private final Outbox outbox;
    private final UnidadeDeTrabalho transacao;
    private final EncerradorDeReserva reservas;
    private final Clock relogio;

    /** Recebe as portas prontas: quem monta é a Composicao (app-spring) ou a demo. */
    public RegistrarResultadoDoBanco(RepositorioDePagamentos repositorio, Outbox outbox, UnidadeDeTrabalho transacao,
                                     EncerradorDeReserva reservas, Clock relogio) {
        this.repositorio = repositorio;
        this.outbox = outbox;
        this.transacao = transacao;
        this.reservas = reservas;
        this.relogio = relogio;
    }

    // <regiao registrar-resultado>
    // Nunca lança para os casos esperados: cada um vira um Resultado. Só um conflito de versão
    // que persiste depois de 3 tentativas sobe como exceção.
    public Resultado executar(ResultadoDoBanco aviso) {
        if (aviso.referencia() == null || aviso.referencia().isBlank()) {
            return new Resultado.Invalido("referencia é obrigatória");
        }
        Status alvo = switch (aviso.status() == null ? "" : aviso.status()) {
            case "LIQUIDADO" -> Status.LIQUIDADO;
            case "REJEITADO" -> Status.REJEITADO;
            // EM_PROCESSAMENTO e outros avisos intermediários não mudam o pagamento.
            default -> null;
        };
        if (alvo == null) {
            return new Resultado.Invalido("só LIQUIDADO e REJEITADO mudam o pagamento; recebido: " + aviso.status());
        }
        for (int tentativa = 1; ; tentativa++) { // sem condição de parada: sai por return ou throw
            Optional<Pagamento> lido = repositorio.porReferencia(aviso.referencia());
            if (lido.isEmpty()) {
                return new Resultado.NaoEncontrado(aviso.referencia());
            }
            Pagamento p = lido.get();
            boolean jaEstava = p.status() == alvo; // aviso repetido: não grava nada, só encerra a reserva de novo
            if (!jaEstava) {
                try {
                    // Só muda o objeto em memória; a máquina de estados recusa, por exemplo, LIQUIDADO depois de REJEITADO.
                    if (alvo == Status.LIQUIDADO) p.liquidar(); else p.rejeitar(aviso.motivo());
                } catch (TransicaoInvalida e) {
                    return new Resultado.Conflito(p.id(), e.getMessage());
                }
                try {
                    transacao.executar(() -> {
                        repositorio.atualizar(p);                  // confere a versão lida
                        outbox.guardar(evento(p));                 // mesma transação da mudança
                        return null;
                    });
                } catch (ConflitoDeVersao e) {
                    if (tentativa == TENTATIVAS_POR_CONFLITO) throw e;
                    continue;                                      // outra operação gravou antes: relê
                }
            }
            // Fora da transação, e também quando o aviso é repetido: é assim que uma queda entre o
            // commit e esta chamada se resolve sozinha na próxima entrega.
            // Se esta chamada viesse antes do commit e a transação falhasse, a reserva estaria
            // encerrada com o pagamento ainda APROVADO: o saldo ficaria livre para gastar de novo.
            if (p.idReservaNoRisco() != null) { // NEGADO e EM_REVISAO não têm reserva (e aqui viram Conflito antes)
                try {
                    reservas.encerrar(p.idReservaNoRisco());
                } catch (RuntimeException e) {
                    return new Resultado.ReservaPendente(p.id(), p.status().name(), e.getMessage());
                }
            }
            return jaEstava ? new Resultado.JaAplicado(p.id(), p.status().name())
                            : new Resultado.Aplicado(p.id(), p.status().name());
        }
    }
    // </regiao registrar-resultado>

    /** PagamentoLiquidado ou PagamentoRejeitado. O id "tipo:pagamento" é único: um pagamento termina uma vez só. */
    private Evento evento(Pagamento p) {
        String tipo = p.status() == Status.LIQUIDADO ? "PagamentoLiquidado" : "PagamentoRejeitado";
        return new Evento(tipo + ":" + p.id(), tipo, p.id(), Map.of(
                "banco", p.banco(), "conta", p.conta(), "valor_centavos", p.valorCentavos(),
                "referencia", p.referencia(), "status", p.status().name(),
                "motivo", p.motivo() == null ? "" : p.motivo()), relogio.instant());
    }
}

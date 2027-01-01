// Papel no exemplo: a entidade central. CriarPagamento a cria e a move de CRIADO para
// APROVADO/NEGADO/EM_REVISAO; RegistrarResultadoDoBanco a move para LIQUIDADO/REJEITADO; os
// repositórios (EmMemoria no núcleo, Jdbc no app-spring) a gravam conferindo a versão.
package exemplos.pagamentos.dominio;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * O pagamento e a sua máquina de estados.
 *
 * <pre>
 *   CRIADO ──risco aprova──▶ APROVADO ──conector aceita──▶ ENVIADO ──webhook──▶ LIQUIDADO
 *      │                        │  │                         └──webhook──▶ REJEITADO
 *      │                        │  └──webhook──▶ LIQUIDADO ou REJEITADO
 *      ├──risco nega──▶ NEGADO   └──conector recusa──▶ REJEITADO
 *      └──risco pede análise──▶ EM_REVISAO
 * </pre>
 *
 * <p>O webhook pode levar de APROVADO direto para o fim: num banco assíncrono, o aviso de
 * liquidação pode chegar antes de a API registrar que o conector aceitou o pedido. Recusar
 * esse aviso deixaria o pagamento preso num estado que o banco já superou.
 *
 * <p>As transições ficam aqui dentro, e não espalhadas em services: quem tem o pagamento só
 * consegue movê-lo pelos caminhos permitidos. A {@code versao} é o controle de concorrência
 * otimista (o "Optimistic Offline Lock" do caderno): cada gravação confere se ninguém mudou o
 * registro desde a leitura.
 */
public final class Pagamento {

    /**
     * Os estados possíveis. CRIADO só existe em memória, durante {@code CriarPagamento}: o
     * pagamento já é gravado aprovado, negado ou em revisão. ENVIADO existe no modelo, mas
     * ninguém o marca neste repositório (quem fala com o banco é a saga, exemplo 04).
     */
    public enum Status {
        CRIADO, APROVADO, EM_REVISAO, NEGADO, ENVIADO, LIQUIDADO, REJEITADO;

        /** Estados de onde o pagamento não sai mais. EM_REVISAO não é final: espera uma pessoa decidir. */
        public boolean finalizado() {
            return this == NEGADO || this == LIQUIDADO || this == REJEITADO;
        }
    }

    private final String id;
    private final String banco;
    private final String conta;
    private final long valorCentavos;
    private final String destino;
    private final String referencia;
    private final Instant criadoEm;
    private Status status;
    private String idReservaNoRisco;
    private String motivo;
    private long versao; // 0 = ainda não gravado; o repositório grava 1 e soma 1 a cada UPDATE

    /** Um pagamento novo, em CRIADO. As validações daqui valem para qualquer caminho de criação. */
    public Pagamento(String id, String banco, String conta, long valorCentavos, String destino, String referencia, Instant criadoEm) {
        if (valorCentavos <= 0) throw new IllegalArgumentException("valor deve ser positivo");
        this.id = Objects.requireNonNull(id);
        this.banco = Objects.requireNonNull(banco);
        this.conta = Objects.requireNonNull(conta);
        this.valorCentavos = valorCentavos;
        this.destino = Objects.requireNonNull(destino);
        this.referencia = Objects.requireNonNull(referencia);
        this.criadoEm = criadoEm;
        this.status = Status.CRIADO;
    }

    /**
     * Reconstrói a partir do que está gravado (usado pelos repositórios). Não passa pelas
     * transições de propósito: o que está no banco já passou por elas quando foi gravado.
     */
    public static Pagamento reconstituir(String id, String banco, String conta, long valor, String destino, String referencia,
                                         Instant criadoEm, Status status, String idReserva, String motivo, long versao) {
        Pagamento p = new Pagamento(id, banco, conta, valor, destino, referencia, criadoEm);
        p.status = status;
        p.idReservaNoRisco = idReserva;
        p.motivo = motivo;
        p.versao = versao;
        return p;
    }

    /** A Risk Engine aprovou e reservou o valor; guardamos o id da reserva para encerrá-la no fim. */
    public void aprovar(String idReserva) {
        mover(Set.of(Status.CRIADO), Status.APROVADO, null);
        this.idReservaNoRisco = idReserva;
    }

    /** A Risk Engine negou (ex.: SALDO_INSUFICIENTE). Fim da linha, sem reserva. */
    public void negar(String motivo) { mover(Set.of(Status.CRIADO), Status.NEGADO, motivo); }

    /** A Risk Engine pediu análise humana (ex.: VALOR_ALTO). O pagamento espera; não há reserva. */
    public void mandarParaRevisao(String motivo) { mover(Set.of(Status.CRIADO), Status.EM_REVISAO, motivo); }

    /** O conector aceitou o pedido no banco. Existe para o modelo ficar completo; só o teste usa. */
    public void marcarEnviado() { mover(Set.of(Status.APROVADO), Status.ENVIADO, null); }

    /** O banco confirmou que o dinheiro mudou de conta. Aceita vir de APROVADO (ver o comentário da classe). */
    public void liquidar() { mover(Set.of(Status.APROVADO, Status.ENVIADO), Status.LIQUIDADO, null); }

    /** O banco recusou (ex.: conta de destino encerrada). O valor reservado volta a ficar disponível. */
    public void rejeitar(String motivo) { mover(Set.of(Status.APROVADO, Status.ENVIADO), Status.REJEITADO, motivo); }

    /**
     * O único jeito de mudar o status: confere se o estado atual está entre os de origem
     * permitidos e, se não estiver, lança {@link TransicaoInvalida} sem mudar nada. Só muda o
     * objeto em memória; gravar é com o repositório, que confere a versão.
     */
    private void mover(Set<Status> de, Status para, String motivo) {
        if (!de.contains(status)) {
            throw new TransicaoInvalida(id, status, para);
        }
        this.status = para;
        this.motivo = motivo;
    }

    /**
     * Chamado pelo repositório depois de gravar com sucesso, para que a próxima gravação deste
     * mesmo objeto confira a versão nova. Fica público porque o repositório está em outro pacote.
     */
    public void versaoGravada(long novaVersao) { this.versao = novaVersao; }

    // Leitores no estilo dos records (id(), e não getId()), para o código ler igual nos dois casos.
    public String id() { return id; }
    public String banco() { return banco; }
    public String conta() { return conta; }
    public long valorCentavos() { return valorCentavos; }
    public String destino() { return destino; }
    public String referencia() { return referencia; }
    public Instant criadoEm() { return criadoEm; }
    public Status status() { return status; }
    public String idReservaNoRisco() { return idReservaNoRisco; }
    public String motivo() { return motivo; }
    public long versao() { return versao; }

    /**
     * Pedido de transição que a máquina de estados não permite (ex.: LIQUIDADO depois de
     * REJEITADO). RegistrarResultadoDoBanco a transforma em 409: repetir não resolve.
     */
    public static final class TransicaoInvalida extends IllegalStateException {
        private static final long serialVersionUID = 1L; // exigido pelo -Xlint:all em exceções (que são Serializable)

        public TransicaoInvalida(String id, Status de, Status para) {
            super("pagamento %s não pode ir de %s para %s".formatted(id, de, para));
        }
    }
}

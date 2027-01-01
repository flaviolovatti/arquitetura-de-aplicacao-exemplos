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

    public enum Status {
        CRIADO, APROVADO, EM_REVISAO, NEGADO, ENVIADO, LIQUIDADO, REJEITADO;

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
    private long versao;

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

    /** Reconstrói a partir do que está gravado (usado pelos repositórios). */
    public static Pagamento reconstituir(String id, String banco, String conta, long valor, String destino, String referencia,
                                         Instant criadoEm, Status status, String idReserva, String motivo, long versao) {
        Pagamento p = new Pagamento(id, banco, conta, valor, destino, referencia, criadoEm);
        p.status = status;
        p.idReservaNoRisco = idReserva;
        p.motivo = motivo;
        p.versao = versao;
        return p;
    }

    public void aprovar(String idReserva) {
        mover(Set.of(Status.CRIADO), Status.APROVADO, null);
        this.idReservaNoRisco = idReserva;
    }

    public void negar(String motivo) { mover(Set.of(Status.CRIADO), Status.NEGADO, motivo); }

    public void mandarParaRevisao(String motivo) { mover(Set.of(Status.CRIADO), Status.EM_REVISAO, motivo); }

    public void marcarEnviado() { mover(Set.of(Status.APROVADO), Status.ENVIADO, null); }

    public void liquidar() { mover(Set.of(Status.APROVADO, Status.ENVIADO), Status.LIQUIDADO, null); }

    public void rejeitar(String motivo) { mover(Set.of(Status.APROVADO, Status.ENVIADO), Status.REJEITADO, motivo); }

    private void mover(Set<Status> de, Status para, String motivo) {
        if (!de.contains(status)) {
            throw new TransicaoInvalida(id, status, para);
        }
        this.status = para;
        this.motivo = motivo;
    }

    /** Chamado pelo repositório depois de gravar com sucesso. */
    public void versaoGravada(long novaVersao) { this.versao = novaVersao; }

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

    public static final class TransicaoInvalida extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public TransicaoInvalida(String id, Status de, Status para) {
            super("pagamento %s não pode ir de %s para %s".formatted(id, de, para));
        }
    }
}

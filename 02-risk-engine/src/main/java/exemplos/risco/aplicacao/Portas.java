package exemplos.risco.aplicacao;

import exemplos.risco.dominio.Tipos.RegistroDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * As portas da Risk Engine: o que o caso de uso precisa do mundo lá fora, descrito na
 * linguagem do caso de uso. As implementações ficam em {@code exemplos.risco.adaptadores}.
 */
public final class Portas {
    private Portas() {}

    /** Onde os saldos ingeridos ficam guardados (o "feature store" da Risk Engine). */
    public interface ArmazemDeSaldos {
        /**
         * Guarda o snapshot se ele for mais novo que o atual. Devolve {@code false} quando o
         * snapshot é descartado (duplicado ou fora de ordem).
         */
        boolean aceitar(SnapshotDeSaldo snapshot);

        Optional<SnapshotDeSaldo> ultimo(String banco, String conta);
    }

    /** Leitura síncrona de saldo no banco, via conector, com prazo. */
    public interface LeitorDeSaldo {
        /** Vazio se não conseguiu ler dentro do orçamento. Nunca lança exceção por timeout. */
        Optional<SnapshotDeSaldo> lerAgora(String banco, String conta, Duration orcamento);
    }

    /** Registro permanente e só de acréscimo (append-only) das decisões. */
    public interface Auditoria {
        void registrar(RegistroDeDecisao registro);

        List<RegistroDeDecisao> daConta(String banco, String conta);

        List<RegistroDeDecisao> todos();
    }
}

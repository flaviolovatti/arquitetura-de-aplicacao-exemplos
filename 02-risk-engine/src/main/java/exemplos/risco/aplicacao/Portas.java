// Papel no exemplo: as portas de saída (Ports & Adapters) do caso de uso. O MotorDeRisco só
// fala com estas interfaces; as implementações ficam em adaptadores/ (EmMemoria para a demo e
// os testes, Http.LeitorDeSaldoViaConector para falar com o conector de verdade). Trocar a
// memória por Postgres ou Redis é escrever outra implementação, sem tocar no motor.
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

        /**
         * O snapshot mais recente da conta. {@code Optional} é uma caixa que pode estar vazia:
         * obriga quem chama a tratar o "não há saldo" em vez de receber um {@code null} surpresa.
         */
        Optional<SnapshotDeSaldo> ultimo(String banco, String conta);
    }

    /** Leitura síncrona de saldo no banco, via conector, com prazo. */
    public interface LeitorDeSaldo {
        /**
         * Vazio se não conseguiu ler dentro do orçamento. Nunca lança exceção por timeout: a
         * falha vira "não sei", e quem decide o que fazer com isso é a política.
         */
        Optional<SnapshotDeSaldo> lerAgora(String banco, String conta, Duration orcamento);
    }

    /** Registro permanente e só de acréscimo (append-only) das decisões: nada é alterado nem apagado. */
    public interface Auditoria {
        /** Acrescenta um registro. */
        void registrar(RegistroDeDecisao registro);

        /** Os registros de uma conta, na ordem em que foram feitos. */
        List<RegistroDeDecisao> daConta(String banco, String conta);

        /** Todos os registros (a demo usa para listar as divergências da sombra). */
        List<RegistroDeDecisao> todos();
    }
}

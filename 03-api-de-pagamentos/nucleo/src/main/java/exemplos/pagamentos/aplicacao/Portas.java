package exemplos.pagamentos.aplicacao;

import exemplos.pagamentos.dominio.Modelos.DecisaoDeRisco;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Portas da API de pagamentos. O núcleo conhece só estas interfaces; o módulo app-spring
 * implementa cada uma com JDBC, RestClient e Kafka, e o pacote adaptadores deste módulo
 * implementa em memória para a demo e os testes.
 */
public final class Portas {
    private Portas() {}

    public interface RepositorioDePagamentos {
        void inserir(Pagamento p);

        /** Grava se a versão ainda é a lida; senão lança {@link ConflitoDeVersao}. */
        void atualizar(Pagamento p);

        Optional<Pagamento> porId(String id);

        /** Pelo EndToEndId, que é o que o banco devolve no webhook. A coluna é única. */
        Optional<Pagamento> porReferencia(String referencia);

        List<Pagamento> todos();
    }

    public static final class ConflitoDeVersao extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ConflitoDeVersao(String id) {
            super("pagamento " + id + " foi alterado por outra operação");
        }
    }

    // <regiao porta-idempotencia>
    /**
     * Guarda as chaves de idempotência. O ciclo de uma chave:
     * <pre>  (não existe) ──iniciar──▶ EM_ANDAMENTO ──concluir──▶ CONCLUIDA(resposta)</pre>
     * O hash do pedido é guardado junto: a mesma chave com outro corpo é erro do cliente, não
     * repetição. Sem isso, um cliente que reaproveite chaves por engano recebe a resposta de
     * outro pagamento achando que é a do seu.
     */
    public interface ArmazemDeIdempotencia {
        sealed interface Situacao {
            record Nova() implements Situacao {}
            record EmAndamento() implements Situacao {}
            record Concluida(Resposta resposta) implements Situacao {}
            record CorpoDiferente() implements Situacao {}
        }

        /** Tenta registrar a chave como em andamento. Tem que ser atômico (INSERT com chave única). */
        Situacao iniciar(String chave, String hashDoPedido);

        void concluir(String chave, Resposta resposta);

        /** Desfaz o "em andamento" quando a operação falhou antes de ter efeito, para permitir nova tentativa. */
        void liberar(String chave);
    }
    // </regiao porta-idempotencia>

    /** A tabela de outbox: eventos gravados na mesma transação do pagamento. */
    public interface Outbox {
        void guardar(Evento e);

        List<Evento> pendentes(int limite);

        void marcarPublicado(String idEvento);
    }

    /** O broker (Kafka/Redpanda em produção). */
    public interface Publicador {
        void publicar(Evento e);
    }

    /** Fronteira de transação. Em Spring, é o {@code TransactionTemplate}/{@code @Transactional}. */
    public interface UnidadeDeTrabalho {
        <T> T executar(Supplier<T> trabalho);
    }

    /** Cliente da Risk Engine (exemplo 02). */
    public interface ClienteDeRisco {
        DecisaoDeRisco decidir(String idTransacao, String banco, String conta, long valorCentavos, String destino);
    }

    /**
     * Encerra uma reserva na Risk Engine quando o pagamento termina: liquidou (o débito já aparece
     * no saldo do banco) ou foi rejeitado (o valor volta a ficar disponível). Tem que ser
     * idempotente: encerrar uma reserva que já não existe não é erro, é trabalho já feito.
     */
    public interface EncerradorDeReserva {
        void encerrar(String idReserva);
    }
}

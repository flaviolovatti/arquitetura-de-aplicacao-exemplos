// Papel no exemplo: as interfaces (portas) que os casos de uso usam para falar com o mundo:
// banco de dados, broker, Risk Engine e transação. Implementações: adaptadores/EmMemoria.java
// (demo e testes) e, no app-spring, persistencia/Jdbc.java e integracao/Integracoes.java.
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
 *
 * <p>É o "Ports &amp; Adapters" (arquitetura hexagonal): o núcleo define o que precisa, em
 * termos dele, e a borda decide como entregar. Por isso o núcleo compila e é testado sem
 * Spring, sem banco e sem rede.
 */
public final class Portas {
    private Portas() {}

    /** Onde os pagamentos ficam gravados (tabela {@code pagamento} no app-spring). */
    public interface RepositorioDePagamentos {
        /** Grava um pagamento novo com versão 1. Um id repetido é erro: o id vem da chave de idempotência. */
        void inserir(Pagamento p);

        /** Grava se a versão ainda é a lida; senão lança {@link ConflitoDeVersao}. */
        void atualizar(Pagamento p);

        Optional<Pagamento> porId(String id);

        /** Pelo EndToEndId, que é o que o banco devolve no webhook. A coluna é única. */
        Optional<Pagamento> porReferencia(String referencia);

        /** Para a demo e os testes contarem pagamentos. */
        List<Pagamento> todos();
    }

    /**
     * Outra operação gravou o mesmo pagamento entre a nossa leitura e a nossa gravação. Quem
     * recebe decide: reler e tentar de novo (RegistrarResultadoDoBanco faz isso até 3 vezes).
     */
    public static final class ConflitoDeVersao extends RuntimeException {
        private static final long serialVersionUID = 1L; // exceções são Serializable; o -Xlint:all pede o campo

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
        /**
         * O que {@code iniciar} encontrou. {@code sealed}: só estes quatro records existem, e o
         * {@code switch} de CriarPagamento trata todos sem {@code default}.
         */
        sealed interface Situacao {
            record Nova() implements Situacao {}
            record EmAndamento() implements Situacao {}
            record Concluida(Resposta resposta) implements Situacao {}
            record CorpoDiferente() implements Situacao {}
        }

        /** Tenta registrar a chave como em andamento. Tem que ser atômico (INSERT com chave única). */
        Situacao iniciar(String chave, String hashDoPedido);

        /** Guarda a resposta junto da chave. Chamado dentro da transação do pagamento, para os dois nascerem juntos. */
        void concluir(String chave, Resposta resposta);

        /** Desfaz o "em andamento" quando a operação falhou antes de ter efeito, para permitir nova tentativa. */
        void liberar(String chave);
    }
    // </regiao porta-idempotencia>

    /** A tabela de outbox: eventos gravados na mesma transação do pagamento. */
    public interface Outbox {
        /** Grava o evento. Tem que rodar dentro da mesma transação da mudança que o originou. */
        void guardar(Evento e);

        /** Os ainda não publicados, na ordem em que foram gravados (a ordem importa para o consumidor). */
        List<Evento> pendentes(int limite);

        /** Chamado pelo relay só depois de o broker confirmar o recebimento. */
        void marcarPublicado(String idEvento);
    }

    /** O broker (Kafka/Redpanda em produção). */
    public interface Publicador {
        /** Publica ou lança exceção. Voltar sem exceção quer dizer "o broker guardou". */
        void publicar(Evento e);
    }

    /**
     * Fronteira de transação. Em Spring, é o {@code TransactionTemplate}/{@code @Transactional}.
     * Tudo o que {@code trabalho} gravar é confirmado junto no fim (commit) ou desfeito junto se
     * ele lançar exceção (rollback). {@code <T>} é um genérico: o tipo que o trabalho devolve.
     */
    public interface UnidadeDeTrabalho {
        <T> T executar(Supplier<T> trabalho);
    }

    /**
     * Cliente da Risk Engine (exemplo 02). Tem que ser idempotente pelo {@code idTransacao}:
     * a mesma transação perguntada duas vezes devolve a mesma decisão e a mesma reserva.
     */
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

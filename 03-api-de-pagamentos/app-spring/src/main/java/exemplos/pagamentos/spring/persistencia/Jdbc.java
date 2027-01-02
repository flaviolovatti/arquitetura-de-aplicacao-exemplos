// Papel no exemplo: os adaptadores de banco de dados do app-spring. Implementam as portas do
// núcleo (Portas.java) sobre as tabelas de schema.sql; a Composicao cria um de cada e os entrega
// aos casos de uso. No núcleo, quem faz este papel é adaptadores/EmMemoria.java.
package exemplos.pagamentos.spring.persistencia;

import exemplos.pagamentos.aplicacao.Portas;
import exemplos.pagamentos.aplicacao.Portas.ArmazemDeIdempotencia;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.Portas.RepositorioDePagamentos;
import exemplos.pagamentos.aplicacao.Portas.UnidadeDeTrabalho;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Adaptadores JDBC das portas do núcleo, com {@link JdbcClient} (Spring 6.1+): SQL explícito,
 * sem ORM. Para um serviço deste tamanho, ver o SQL é uma vantagem: a outbox e a idempotência
 * dependem de detalhes (chave única, ordem, UPDATE condicional) que um ORM esconderia.
 *
 * <p>Para quem nunca usou: {@code JdbcClient} é uma fachada do Spring sobre o JDBC. Você escreve
 * o SQL com parâmetros nomeados ({@code :id}), passa os valores com {@code .param}, e termina
 * com {@code .update()} (devolve quantas linhas mudaram) ou {@code .query(...)} (converte cada
 * linha com uma função). Ele pega a conexão do pool, participa da transação aberta, se houver, e
 * traduz erros do banco em exceções do Spring, como {@link DuplicateKeyException}.
 *
 * <p>Os adaptadores são {@code record}s: só guardam as dependências que recebem no construtor.
 */
public final class Jdbc {
    private Jdbc() {}

    /**
     * Transação: o {@link TransactionTemplate} é o jeito programático de fazer o que o @Transactional faz.
     * {@code execute} abre a transação, roda o código e faz commit; se o código lançar exceção
     * não verificada, faz rollback e relança. Todo {@code JdbcClient} chamado dentro dele, na
     * mesma thread, usa a mesma conexão e por isso entra na mesma transação.
     *
     * <p>Por que não {@code @Transactional}? A anotação funciona por proxy em beans do Spring, e o
     * caso de uso está no núcleo, que não conhece Spring. A porta {@code UnidadeDeTrabalho} deixa
     * o núcleo marcar onde a transação começa e termina sem importar nada do framework.
     */
    public record Transacao(TransactionTemplate template) implements UnidadeDeTrabalho {
        @Override
        public <T> T executar(Supplier<T> trabalho) {
            return template.execute(status -> trabalho.get());
        }
    }

    /** A tabela {@code pagamento}. */
    public record Pagamentos(JdbcClient jdbc) implements RepositorioDePagamentos {
        /** INSERT com versão 1. Um id repetido estoura a chave primária (o caso de uso evita isso com a chave de idempotência). */
        @Override
        public void inserir(Pagamento p) {
            jdbc.sql("""
                    INSERT INTO pagamento (id, banco, conta, valor_centavos, destino, referencia, status, id_reserva, motivo, criado_em, versao)
                    VALUES (:id, :banco, :conta, :valor, :destino, :ref, :status, :reserva, :motivo, :criado, 1)""")
                    .params(Map.of("id", p.id(), "banco", p.banco(), "conta", p.conta(), "valor", p.valorCentavos(),
                            "destino", p.destino(), "ref", p.referencia(), "status", p.status().name(), "criado", ts(p.criadoEm())))
                    // Fora do Map.of porque podem ser null, e Map.of recusa null.
                    .param("reserva", p.idReservaNoRisco())
                    .param("motivo", p.motivo())
                    .update();
            p.versaoGravada(1);
        }

        // <regiao update-otimista>
        @Override
        public void atualizar(Pagamento p) {
            // O WHERE com a versão lida é o controle otimista: se outra operação gravou antes,
            // nenhuma linha é afetada e a operação perde, em vez de sobrescrever em silêncio.
            int linhas = jdbc.sql("""
                    UPDATE pagamento SET status = :status, id_reserva = :reserva, motivo = :motivo, versao = versao + 1
                    WHERE id = :id AND versao = :versao""")
                    .param("status", p.status().name()).param("reserva", p.idReservaNoRisco()).param("motivo", p.motivo())
                    .param("id", p.id()).param("versao", p.versao())
                    .update();
            if (linhas == 0) throw new Portas.ConflitoDeVersao(p.id());
            p.versaoGravada(p.versao() + 1);
        }
        // </regiao update-otimista>

        @Override
        public Optional<Pagamento> porId(String id) {
            return jdbc.sql("SELECT * FROM pagamento WHERE id = :id").param("id", id).query(Pagamentos::ler).optional();
        }

        /** Pela coluna referencia (única): é por ela que o aviso do banco encontra o pagamento. */
        @Override
        public Optional<Pagamento> porReferencia(String referencia) {
            return jdbc.sql("SELECT * FROM pagamento WHERE referencia = :ref").param("ref", referencia).query(Pagamentos::ler).optional();
        }

        @Override
        public List<Pagamento> todos() {
            return jdbc.sql("SELECT * FROM pagamento ORDER BY criado_em").query(Pagamentos::ler).list();
        }

        /** Converte uma linha do SELECT em Pagamento. É o "RowMapper" passado para {@code query}. */
        private static Pagamento ler(ResultSet rs, int linha) throws SQLException {
            return Pagamento.reconstituir(rs.getString("id"), rs.getString("banco"), rs.getString("conta"),
                    rs.getLong("valor_centavos"), rs.getString("destino"), rs.getString("referencia"),
                    rs.getObject("criado_em", OffsetDateTime.class).toInstant(), Pagamento.Status.valueOf(rs.getString("status")),
                    rs.getString("id_reserva"), rs.getString("motivo"), rs.getLong("versao"));
        }
    }

    // <regiao idempotencia-jdbc>
    // A tabela chave_idempotencia. iniciar roda FORA de transação (autocommit): o INSERT da chave
    // precisa ficar visível para os outros pedidos na hora, antes de a Risk Engine ser chamada.
    public record Idempotencia(JdbcClient jdbc, Clock relogio, Duration prazoDeAndamento) implements ArmazemDeIdempotencia {
        @Override
        public Situacao iniciar(String chave, String hash) {
            // Poucas voltas bastam: cada volta extra exige que outro pedido pegue e libere a chave
            // exatamente entre o nosso INSERT e o nosso SELECT.
            for (int tentativa = 1; tentativa <= 3; tentativa++) {
                try {
                    // A chave primária faz o trabalho pesado: de N inserts simultâneos, um ganha.
                    jdbc.sql("INSERT INTO chave_idempotencia (chave, hash_pedido, iniciada_em) VALUES (:c, :h, :t)")
                            .param("c", chave).param("h", hash).param("t", ts(relogio.instant())).update();
                    return new Situacao.Nova();
                } catch (DuplicateKeyException jaExiste) { // outro pedido já tinha a chave: ver em que estado ela está
                    // optional(), e não single(): se o dono da chave a liberou (a operação dele falhou)
                    // entre o nosso INSERT e este SELECT, não há linha. A chave está livre: volta e
                    // tenta o INSERT de novo, em vez de estourar exceção e devolver 500 ao cliente.
                    Optional<Situacao> s = jdbc.sql("SELECT * FROM chave_idempotencia WHERE chave = :c").param("c", chave)
                            .query((rs, i) -> situacao(rs, chave, hash)).optional();
                    if (s.isPresent()) return s.get();
                }
            }
            return new Situacao.EmAndamento(); // a chave não para quieta: 409, e o cliente repete depois
        }

        /** Decide a Situacao a partir da linha lida: corpo diferente, concluída, abandonada ou em andamento. */
        private Situacao situacao(ResultSet rs, String chave, String hash) throws SQLException {
            if (!rs.getString("hash_pedido").equals(hash)) return new Situacao.CorpoDiferente();
            if (rs.getObject("status_http") != null) {
                return new Situacao.Concluida(new Resposta(rs.getInt("status_http"), rs.getString("pagamento_id"),
                        rs.getString("estado"), rs.getString("detalhe")));
            }
            Instant iniciada = rs.getObject("iniciada_em", OffsetDateTime.class).toInstant();
            if (Duration.between(iniciada, relogio.instant()).compareTo(prazoDeAndamento) > 0) {
                // Abandonada (o processo que a pegou morreu): assume, se ninguém assumiu antes.
                // O "AND iniciada_em = :antes" faz deste UPDATE um compare-and-set: de dois pedidos
                // que chegam juntos, só um muda a linha (assumiu == 1); o outro recebe 409.
                int assumiu = jdbc.sql("UPDATE chave_idempotencia SET iniciada_em = :agora WHERE chave = :c AND iniciada_em = :antes AND status_http IS NULL")
                        .param("agora", ts(relogio.instant())).param("c", chave).param("antes", ts(iniciada)).update();
                if (assumiu == 1) return new Situacao.Nova();
            }
            return new Situacao.EmAndamento();
        }
        // </regiao idempotencia-jdbc>

        /** Grava a resposta na linha da chave. Roda dentro da transação do pagamento (Transacao). */
        @Override
        public void concluir(String chave, Resposta r) {
            jdbc.sql("UPDATE chave_idempotencia SET status_http = :s, pagamento_id = :p, estado = :e, detalhe = :d WHERE chave = :c")
                    .param("s", r.status()).param("p", r.pagamentoId()).param("e", r.estado()).param("d", r.detalhe())
                    .param("c", chave).update();
        }

        /** Apaga a chave se ainda não foi concluída. O "status_http IS NULL" protege uma resposta já guardada. */
        @Override
        public void liberar(String chave) {
            jdbc.sql("DELETE FROM chave_idempotencia WHERE chave = :c AND status_http IS NULL").param("c", chave).update();
        }
    }

    /** A tabela {@code outbox}. */
    public record TabelaOutbox(JdbcClient jdbc, Clock relogio) implements Outbox {
        /** INSERT do evento; a coluna posicao (identidade) dá a ordem. id_evento é único: o mesmo evento não entra duas vezes. */
        @Override
        public void guardar(Evento e) {
            jdbc.sql("INSERT INTO outbox (id_evento, tipo, pagamento_id, dados_json, ocorrido_em) VALUES (:id, :tipo, :pg, :dados, :t)")
                    .param("id", e.id()).param("tipo", e.tipo()).param("pg", e.pagamentoId())
                    .param("dados", ParaJson.de(e.dados())).param("t", ts(e.ocorridoEm())).update();
        }

        @Override
        public List<Evento> pendentes(int limite) {
            // Com vários relays, acrescente FOR UPDATE SKIP LOCKED (Postgres) para dividirem o trabalho.
            return jdbc.sql("SELECT * FROM outbox WHERE publicado_em IS NULL ORDER BY posicao LIMIT :n")
                    .param("n", limite)
                    .query((rs, i) -> new Evento(rs.getString("id_evento"), rs.getString("tipo"), rs.getString("pagamento_id"),
                            // Os dados já estão em JSON: vão numa chave "json" que Integracoes.envelope reconhece.
                            Map.of("json", rs.getString("dados_json")), rs.getObject("ocorrido_em", OffsetDateTime.class).toInstant()))
                    .list();
        }

        /** Preenche publicado_em: o evento sai da lista de pendentes. */
        @Override
        public void marcarPublicado(String idEvento) {
            jdbc.sql("UPDATE outbox SET publicado_em = :t WHERE id_evento = :id")
                    .param("t", ts(relogio.instant())).param("id", idEvento).update();
        }
    }

    /** Instant em UTC, no tipo que o driver JDBC entende para TIMESTAMP WITH TIME ZONE. */
    static OffsetDateTime ts(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }

    /** Alternativa para drivers antigos; não é usada (daí o SuppressWarnings, que cala o aviso). */
    @SuppressWarnings("unused")
    private static Timestamp legado(Instant i) {
        return Timestamp.from(i); // se o seu driver não aceitar OffsetDateTime
    }
}

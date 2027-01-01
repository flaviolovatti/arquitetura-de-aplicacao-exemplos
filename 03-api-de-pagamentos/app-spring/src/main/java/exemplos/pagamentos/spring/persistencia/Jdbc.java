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
 */
public final class Jdbc {
    private Jdbc() {}

    /** Transação: o {@link TransactionTemplate} é o jeito programático de fazer o que o @Transactional faz. */
    public record Transacao(TransactionTemplate template) implements UnidadeDeTrabalho {
        @Override
        public <T> T executar(Supplier<T> trabalho) {
            return template.execute(status -> trabalho.get());
        }
    }

    public record Pagamentos(JdbcClient jdbc) implements RepositorioDePagamentos {
        @Override
        public void inserir(Pagamento p) {
            jdbc.sql("""
                    INSERT INTO pagamento (id, banco, conta, valor_centavos, destino, referencia, status, id_reserva, motivo, criado_em, versao)
                    VALUES (:id, :banco, :conta, :valor, :destino, :ref, :status, :reserva, :motivo, :criado, 1)""")
                    .params(Map.of("id", p.id(), "banco", p.banco(), "conta", p.conta(), "valor", p.valorCentavos(),
                            "destino", p.destino(), "ref", p.referencia(), "status", p.status().name(), "criado", ts(p.criadoEm())))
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

        @Override
        public Optional<Pagamento> porReferencia(String referencia) {
            return jdbc.sql("SELECT * FROM pagamento WHERE referencia = :ref").param("ref", referencia).query(Pagamentos::ler).optional();
        }

        @Override
        public List<Pagamento> todos() {
            return jdbc.sql("SELECT * FROM pagamento ORDER BY criado_em").query(Pagamentos::ler).list();
        }

        private static Pagamento ler(ResultSet rs, int linha) throws SQLException {
            return Pagamento.reconstituir(rs.getString("id"), rs.getString("banco"), rs.getString("conta"),
                    rs.getLong("valor_centavos"), rs.getString("destino"), rs.getString("referencia"),
                    rs.getObject("criado_em", OffsetDateTime.class).toInstant(), Pagamento.Status.valueOf(rs.getString("status")),
                    rs.getString("id_reserva"), rs.getString("motivo"), rs.getLong("versao"));
        }
    }

    // <regiao idempotencia-jdbc>
    public record Idempotencia(JdbcClient jdbc, Clock relogio, Duration prazoDeAndamento) implements ArmazemDeIdempotencia {
        @Override
        public Situacao iniciar(String chave, String hash) {
            try {
                // A chave primária faz o trabalho pesado: de N inserts simultâneos, um ganha.
                jdbc.sql("INSERT INTO chave_idempotencia (chave, hash_pedido, iniciada_em) VALUES (:c, :h, :t)")
                        .param("c", chave).param("h", hash).param("t", ts(relogio.instant())).update();
                return new Situacao.Nova();
            } catch (DuplicateKeyException jaExiste) {
                return jdbc.sql("SELECT * FROM chave_idempotencia WHERE chave = :c").param("c", chave)
                        .query((rs, i) -> situacao(rs, chave, hash)).single();
            }
        }

        private Situacao situacao(ResultSet rs, String chave, String hash) throws SQLException {
            if (!rs.getString("hash_pedido").equals(hash)) return new Situacao.CorpoDiferente();
            if (rs.getObject("status_http") != null) {
                return new Situacao.Concluida(new Resposta(rs.getInt("status_http"), rs.getString("pagamento_id"),
                        rs.getString("estado"), rs.getString("detalhe")));
            }
            Instant iniciada = rs.getObject("iniciada_em", OffsetDateTime.class).toInstant();
            if (Duration.between(iniciada, relogio.instant()).compareTo(prazoDeAndamento) > 0) {
                // Abandonada (o processo que a pegou morreu): assume, se ninguém assumiu antes.
                int assumiu = jdbc.sql("UPDATE chave_idempotencia SET iniciada_em = :agora WHERE chave = :c AND iniciada_em = :antes AND status_http IS NULL")
                        .param("agora", ts(relogio.instant())).param("c", chave).param("antes", ts(iniciada)).update();
                if (assumiu == 1) return new Situacao.Nova();
            }
            return new Situacao.EmAndamento();
        }
        // </regiao idempotencia-jdbc>

        @Override
        public void concluir(String chave, Resposta r) {
            jdbc.sql("UPDATE chave_idempotencia SET status_http = :s, pagamento_id = :p, estado = :e, detalhe = :d WHERE chave = :c")
                    .param("s", r.status()).param("p", r.pagamentoId()).param("e", r.estado()).param("d", r.detalhe())
                    .param("c", chave).update();
        }

        @Override
        public void liberar(String chave) {
            jdbc.sql("DELETE FROM chave_idempotencia WHERE chave = :c AND status_http IS NULL").param("c", chave).update();
        }
    }

    public record TabelaOutbox(JdbcClient jdbc, Clock relogio) implements Outbox {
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
                            Map.of("json", rs.getString("dados_json")), rs.getObject("ocorrido_em", OffsetDateTime.class).toInstant()))
                    .list();
        }

        @Override
        public void marcarPublicado(String idEvento) {
            jdbc.sql("UPDATE outbox SET publicado_em = :t WHERE id_evento = :id")
                    .param("t", ts(relogio.instant())).param("id", idEvento).update();
        }
    }

    static OffsetDateTime ts(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }

    @SuppressWarnings("unused")
    private static Timestamp legado(Instant i) {
        return Timestamp.from(i); // se o seu driver não aceitar OffsetDateTime
    }
}

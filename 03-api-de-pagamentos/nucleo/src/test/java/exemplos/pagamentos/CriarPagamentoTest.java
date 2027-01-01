// Papel no exemplo: testes do caso de uso CriarPagamento, do RelayDoOutbox e da máquina de estados
// de Pagamento, com os adaptadores em memória. O teste equivalente com JDBC de verdade está em
// app-spring/src/test/.../PagamentosSpringTest.java.
package exemplos.pagamentos;

import exemplos.pagamentos.adaptadores.EmMemoria;
import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.Portas;
import exemplos.pagamentos.aplicacao.RelayDoOutbox;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Pagamento;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * O JUnit cria uma instância nova desta classe para cada {@code @Test}: por isso os campos abaixo
 * (banco em memória, Risk Engine falsa) começam vazios em todo teste. O RiscoFalso aprova até
 * R$ 500,00 (50_000 centavos) e nega acima disso.
 */
class CriarPagamentoTest {

    final Clock relogio = Clock.systemUTC();
    final EmMemoria db = new EmMemoria(relogio);
    final EmMemoria.RiscoFalso risco = new EmMemoria.RiscoFalso(50_000);
    final CriarPagamento criar = new CriarPagamento(db.idempotencia, db.repositorio, db.outboxPorta, db, risco, relogio);
    final PedidoDePagamento pedido = new PedidoDePagamento("aurora", "ana-001", 10_000, "loja");

    @Test
    @DisplayName("repetir com a mesma chave devolve a mesma resposta e não cria outro pagamento")
    // Garantia: repetição não duplica. Prova: duas chamadas com a chave k1 devolvem respostas
    // iguais (equals do record) e há um só pagamento e um só evento na outbox.
    void idempotente() {
        Resposta a = criar.executar("k1", pedido);
        Resposta b = criar.executar("k1", pedido);
        assertEquals(a, b);
        assertEquals(1, db.repositorio.todos().size());
        assertEquals(1, db.outboxPorta.pendentes(10).size());
    }

    @Test
    @DisplayName("sem chave é 400; chave reaproveitada com outro corpo é 422")
    // Garantia: o contrato de erros da seção 4.3. Prova: chave em branco dá 400; a mesma chave com
    // 1 centavo a mais dá 422 em vez de devolver a resposta do primeiro pedido.
    void validacoes() {
        assertEquals(400, criar.executar(" ", pedido).status());
        criar.executar("k2", pedido);
        assertEquals(422, criar.executar("k2", new PedidoDePagamento("aurora", "ana-001", 10_001, "loja")).status());
    }

    @Test
    @DisplayName("negado pelo risco também é gravado e gera evento")
    // Garantia: negado também é um resultado que os outros serviços precisam saber. Prova: R$ 900,00
    // passa do limite do RiscoFalso, o pagamento fica NEGADO e a outbox tem PagamentoNegado.
    void negado() {
        Resposta r = criar.executar("k3", new PedidoDePagamento("aurora", "ana-001", 90_000, "loja"));
        assertEquals("NEGADO", r.estado());
        assertEquals("PagamentoNegado", db.outboxPorta.pendentes(10).getFirst().tipo());
    }

    @Test
    @DisplayName("o relay publica pelo menos uma vez e para quando o broker falha")
    // Garantia: com o broker fora, nada é marcado como publicado e nada se perde. Prova: 0 publicados
    // com falha, 2 quando volta, e 0 no ciclo seguinte (os dois já ficaram marcados).
    void relay() {
        criar.executar("k4", pedido);
        criar.executar("k5", new PedidoDePagamento("aurora", "ana-001", 20_000, "loja"));
        var broker = new EmMemoria.Broker();
        var relay = new RelayDoOutbox(db.outboxPorta, broker);
        broker.falhar = true;
        assertEquals(0, relay.executarUmaVez());
        broker.falhar = false;
        assertEquals(2, relay.executarUmaVez());
        assertEquals(0, relay.executarUmaVez());
    }

    @Test
    @DisplayName("controle otimista: duas atualizações a partir da mesma leitura, a segunda perde")
    // Garantia: controle otimista. Prova: duas leituras da mesma versão; a primeira grava (versão
    // sobe), a segunda recebe ConflitoDeVersao e o gravado continua ENVIADO, sem sobrescrita.
    void versao() {
        criar.executar("k6", pedido);
        String id = db.repositorio.todos().getFirst().id();
        Pagamento leitura1 = db.repositorio.porId(id).orElseThrow();
        Pagamento leitura2 = db.repositorio.porId(id).orElseThrow();
        leitura1.marcarEnviado();
        db.executar(() -> { db.repositorio.atualizar(leitura1); return null; });
        leitura2.rejeitar("timeout");
        assertThrows(Portas.ConflitoDeVersao.class, () -> db.executar(() -> { db.repositorio.atualizar(leitura2); return null; }));
        assertEquals(Pagamento.Status.ENVIADO, db.repositorio.porId(id).orElseThrow().status());
    }

    @Test
    @DisplayName("a máquina de estados recusa transições inválidas")
    // Garantia: só os caminhos da máquina de estados são possíveis. Prova: liquidar a partir de
    // CRIADO lança TransicaoInvalida; o caminho aprovar → enviar → liquidar chega a um estado final.
    void transicoes() {
        var p = new Pagamento("p", "aurora", "c", 100, "d", "E2E", relogio.instant());
        assertThrows(Pagamento.TransicaoInvalida.class, p::liquidar);
        p.aprovar("r");
        p.marcarEnviado();
        p.liquidar();
        assertTrue(p.status().finalizado());
    }
}

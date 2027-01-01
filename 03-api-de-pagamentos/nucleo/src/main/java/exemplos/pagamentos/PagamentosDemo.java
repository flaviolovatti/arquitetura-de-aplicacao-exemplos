// Papel no exemplo: a demo do núcleo. Roda os sete cenários da página (antes e depois) com os
// adaptadores em memória de EmMemoria.java, sem rede nem Docker. A saída fica gravada em
// docs/saidas/ e aparece na página docs/03-api-de-pagamentos.html.
package exemplos.pagamentos;

import exemplos.pagamentos.adaptadores.EmMemoria;
import exemplos.pagamentos.aplicacao.CriarPagamento;
import exemplos.pagamentos.aplicacao.CriarPagamentoIngenuo;
import exemplos.pagamentos.aplicacao.Portas.Outbox;
import exemplos.pagamentos.aplicacao.RegistrarResultadoDoBanco;
import exemplos.pagamentos.aplicacao.RelayDoOutbox;
import exemplos.pagamentos.dominio.Modelos.Evento;
import exemplos.pagamentos.dominio.Modelos.PedidoDePagamento;
import exemplos.pagamentos.dominio.Modelos.Resposta;
import exemplos.pagamentos.dominio.Modelos.ResultadoDoBanco;
import exemplos.pagamentos.dominio.Pagamento;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Demo da API de pagamentos: idempotência e outbox, antes e depois, e o resultado que o banco avisa.
 *
 * <pre>./mvnw -q -pl 03-api-de-pagamentos/nucleo compile exec:java</pre>
 */
public final class PagamentosDemo {

    static final Clock RELOGIO = Clock.systemUTC();
    // A Ana paga R$ 120,00 (12_000 centavos; o "_" é só separador visual) à loja do bairro.
    static final PedidoDePagamento PEDIDO = new PedidoDePagamento("aurora", "ana-001", 12_000, "loja-do-bairro");

    /** Roda os cenários em ordem. {@code throws Exception}: o cenário 3 espera threads. */
    public static void main(String[] args) throws Exception {
        retryDoCliente();
        mesmaChaveOutroCorpo();
        chaveConcorrente();
        escritaDupla();
        brokerForaDoAr();
        quedaDentroDaTransacao();
        resultadoDoBanco();
    }

    /** Cenário 1: o mesmo pedido três vezes, sem e com Idempotency-Key. */
    static void retryDoCliente() {
        titulo("1. O app do cliente repete o POST 3 vezes (timeout no 4G)");
        var db = new EmMemoria(RELOGIO);
        var ingenuo = new CriarPagamentoIngenuo(db.repositorio, new EmMemoria.Broker(), RELOGIO);
        for (int i = 0; i < 3; i++) ingenuo.executar(PEDIDO);
        System.out.printf("  sem idempotência: %d pagamentos criados (cliente cobrado 3 vezes)%n", db.repositorio.todos().size());

        var db2 = new EmMemoria(RELOGIO);
        var criar = caso(db2, new EmMemoria.RiscoFalso(1_000_000));
        List<Resposta> respostas = new ArrayList<>();
        for (int i = 0; i < 3; i++) respostas.add(criar.executar("chave-app-123", PEDIDO));
        System.out.printf("  com Idempotency-Key: %d pagamento, respostas iguais: %s (%s)%n", db2.repositorio.todos().size(),
                respostas.stream().distinct().count() == 1 ? "sim" : "não", respostas.getFirst().pagamentoId());
    }

    /** Cenário 2: a chave já usada, agora com outro valor e destino. Tem que ser 422, não a resposta antiga. */
    static void mesmaChaveOutroCorpo() {
        titulo("2. A mesma chave reaproveitada com outro valor");
        var db = new EmMemoria(RELOGIO);
        var criar = caso(db, new EmMemoria.RiscoFalso(1_000_000));
        criar.executar("chave-1", PEDIDO);
        Resposta r = criar.executar("chave-1", new PedidoDePagamento("aurora", "ana-001", 99_000, "outra-loja"));
        System.out.printf("  HTTP %d: %s%n", r.status(), r.detalhe());
    }

    /** Cenário 3: dez threads com a mesma chave ao mesmo tempo. Só uma pode ganhar a chave. */
    static void chaveConcorrente() throws Exception {
        titulo("3. Dez requisições simultâneas com a mesma chave (o usuário clicou várias vezes)");
        var db = new EmMemoria(RELOGIO);
        var risco = new EmMemoria.RiscoFalso(1_000_000);
        risco.latenciaMs = 100; // a Risk Engine leva 100 ms: as outras requisições chegam enquanto isso
        var criar = caso(db, risco);
        List<Callable<Resposta>> tarefas = new ArrayList<>();
        for (int i = 0; i < 10; i++) tarefas.add(() -> criar.executar("chave-clique", PEDIDO));
        Map<Integer, Integer> porStatus = new TreeMap<>();
        // Virtual threads: threads leves do Java 21+, uma por tarefa. O try-with-resources espera
        // todas terminarem ao fechar o executor; invokeAll dispara as dez juntas.
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Resposta> f : ex.invokeAll(tarefas)) porStatus.merge(f.get().status(), 1, Integer::sum);
        }
        System.out.printf("  respostas por status HTTP: %s; pagamentos criados: %d%n", porStatus, db.repositorio.todos().size());
        System.out.println("  (409 = \"ainda em processamento, tente de novo\"; as repetições depois do fim recebem o 201 original)");
    }

    /** Cenário 4: o processo morre logo depois do INSERT. Escrita dupla perde o evento; outbox não. */
    static void escritaDupla() {
        titulo("4. O processo cai logo depois de gravar o pagamento");
        var db = new EmMemoria(RELOGIO);
        var broker = new EmMemoria.Broker();
        var ingenuo = new CriarPagamentoIngenuo(db.repositorio, broker, RELOGIO);
        ingenuo.cairDepoisDeGravar = true;
        try { ingenuo.executar(PEDIDO); } catch (IllegalStateException queda) { /* o processo morreu */ }
        System.out.printf("  escrita dupla: %d pagamento no banco, %d evento no broker -> ninguém vai enviar este pagamento%n",
                db.repositorio.todos().size(), broker.recebidos.size());

        var db2 = new EmMemoria(RELOGIO);
        var broker2 = new EmMemoria.Broker();
        caso(db2, new EmMemoria.RiscoFalso(1_000_000)).executar("chave-queda", PEDIDO);
        // ... e o processo cai aqui, antes de o relay rodar. Ao subir de novo:
        int publicados = new RelayDoOutbox(db2.outboxPorta, broker2).executarUmaVez();
        System.out.printf("  outbox: o evento ficou gravado junto com o pagamento; ao reiniciar, o relay publicou %d evento (%s)%n",
                publicados, broker2.recebidos.getFirst().tipo());
    }

    /** Cenário 5: o broker está fora do ar. A API não depende dele para responder; o relay espera. */
    static void brokerForaDoAr() {
        titulo("5. O broker está fora do ar quando o pagamento é criado");
        var db = new EmMemoria(RELOGIO);
        var broker = new EmMemoria.Broker();
        var relay = new RelayDoOutbox(db.outboxPorta, broker);
        broker.falhar = true;
        Resposta r = caso(db, new EmMemoria.RiscoFalso(1_000_000)).executar("chave-broker", PEDIDO);
        int tentativa1 = relay.executarUmaVez();
        broker.falhar = false;
        int tentativa2 = relay.executarUmaVez();
        System.out.printf("  a API respondeu %d mesmo com o broker caído; relay: %d publicado com o broker fora, %d quando voltou%n",
                r.status(), tentativa1, tentativa2);
    }

    /**
     * Cenário 6: a gravação na outbox falha depois do INSERT do pagamento, dentro da transação.
     * O rollback desfaz o INSERT e a chave é liberada, então a repetição funciona.
     */
    static void quedaDentroDaTransacao() {
        titulo("6. Falha no meio da transação (depois do INSERT, antes do commit)");
        var db = new EmMemoria(RELOGIO);
        var falharUmaVez = new AtomicBoolean(true); // getAndSet(false): falha na primeira chamada e nunca mais
        Outbox outboxQueFalha = new Outbox() {
            public void guardar(Evento e) {
                if (falharUmaVez.getAndSet(false)) throw new IllegalStateException("disco cheio");
                db.outboxPorta.guardar(e);
            }
            public List<Evento> pendentes(int limite) { return db.outboxPorta.pendentes(limite); }
            public void marcarPublicado(String id) { db.outboxPorta.marcarPublicado(id); }
        };
        var criar = new CriarPagamento(db.idempotencia, db.repositorio, outboxQueFalha, db, new EmMemoria.RiscoFalso(1_000_000), RELOGIO);
        try { criar.executar("chave-tx", PEDIDO); } catch (IllegalStateException e) { /* erro 500 para o cliente */ }
        System.out.printf("  depois da falha: %d pagamento, %d evento (rollback desfez o INSERT)%n",
                db.repositorio.todos().size(), db.eventosNaOutbox().size());
        Resposta r = criar.executar("chave-tx", PEDIDO);
        System.out.printf("  o cliente repete com a mesma chave: HTTP %d, %d pagamento, %d evento%n",
                r.status(), db.repositorio.todos().size(), db.eventosNaOutbox().size());
    }

    // <regiao demo-resultado>
    // Cenário 7: o aviso do banco chega pelo receptor (06). Mostra o antes (reserva aberta), o
    // aviso aplicado, repetido, contraditório e a Risk Engine fora do ar no encerramento.
    static void resultadoDoBanco() {
        titulo("7. O banco avisa como o pagamento terminou (webhook, exemplo 06)");
        var db = new EmMemoria(RELOGIO);
        var risco = new EmMemoria.RiscoFalso(1_000_000);
        var criar = caso(db, risco);
        var registrar = new RegistrarResultadoDoBanco(db.repositorio, db.outboxPorta, db, risco, RELOGIO);
        Pagamento p = db.repositorio.porId(criar.executar("chave-liquida", PEDIDO).pagamentoId()).orElseThrow();
        System.out.printf("  sem o aviso: o pagamento fica %s e a reserva fica aberta (%d), descontando o valor do saldo%n",
                p.status(), risco.abertas());

        var liquidou = new ResultadoDoBanco(p.referencia(), "LIQUIDADO", null);
        System.out.printf("  LIQUIDADO: %s; reservas abertas: %d%n", registrar.executar(liquidou), risco.abertas());
        var repetido = registrar.executar(liquidou);
        registrar.executar(liquidou);
        System.out.printf("  o mesmo aviso mais 2 vezes: %s; eventos PagamentoLiquidado na outbox: %d%n",
                repetido, contar(db, "PagamentoLiquidado"));

        Pagamento q = db.repositorio.porId(criar.executar("chave-rejeita", PEDIDO).pagamentoId()).orElseThrow();
        var rejeitou = new ResultadoDoBanco(q.referencia(), "REJEITADO", "conta de destino encerrada");
        System.out.printf("  REJEITADO de outro pagamento: %s; a reserva foi liberada (abertas: %d)%n", registrar.executar(rejeitou), risco.abertas());
        System.out.printf("  LIQUIDADO depois do REJEITADO: %s%n", registrar.executar(new ResultadoDoBanco(q.referencia(), "LIQUIDADO", null)));

        Pagamento s = db.repositorio.porId(criar.executar("chave-risco-fora", PEDIDO).pagamentoId()).orElseThrow();
        var aviso = new ResultadoDoBanco(s.referencia(), "LIQUIDADO", null);
        risco.falharAoEncerrar = true;
        System.out.printf("  Risk Engine fora do ar: %s -> HTTP 503, o receptor repete%n", registrar.executar(aviso).getClass().getSimpleName());
        System.out.printf("    o status já ficou gravado: %s; reservas abertas: %d%n",
                db.repositorio.porId(s.id()).orElseThrow().status(), risco.abertas());
        risco.falharAoEncerrar = false;
        System.out.printf("  a repetição: %s; reservas abertas: %d%n", registrar.executar(aviso).getClass().getSimpleName(), risco.abertas());
    }
    // </regiao demo-resultado>

    /** Quantos eventos de um tipo há na outbox (publicados ou não). */
    static long contar(EmMemoria db, String tipo) {
        return db.eventosNaOutbox().stream().filter(e -> e.tipo().equals(tipo)).count();
    }

    /** Monta o CriarPagamento com as portas em memória: é o papel da Composicao no app-spring. */
    static CriarPagamento caso(EmMemoria db, EmMemoria.RiscoFalso risco) {
        return new CriarPagamento(db.idempotencia, db.repositorio, db.outboxPorta, db, risco, RELOGIO);
    }

    /** Linha em branco e o título do cenário. */
    static void titulo(String t) {
        System.out.println();
        System.out.println(t);
    }
}

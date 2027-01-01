// Papel no exemplo: a demo, sem rede. Roda os cinco cenários da página (gasto duplo,
// idempotência, frescor e orçamento, ingestão fora de ordem, modo sombra) montando as peças
// em memória de adaptadores/EmMemoria. A saída é copiada para docs/02-risk-engine.html por
// scripts/docs.py, então mudar um texto impresso aqui muda a página.
package exemplos.risco;

import exemplos.risco.adaptadores.EmMemoria;
import exemplos.risco.aplicacao.AvaliadorDeRisco;
import exemplos.risco.aplicacao.MotorDeRisco;
import exemplos.risco.aplicacao.MotorIngenuo;
import exemplos.risco.aplicacao.Reservas;
import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Politica;
import exemplos.risco.dominio.Regra;
import exemplos.risco.dominio.Tipos;
import exemplos.risco.dominio.Tipos.ModoDeFalha;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Demo da Risk Engine: cinco cenários, cada um mostrando um problema e a solução.
 *
 * <pre>./mvnw -q -pl 02-risk-engine compile exec:java</pre>
 */
public final class RiskEngineDemo {

    static final Clock RELOGIO = Clock.systemUTC(); // relógio real: o cenário 3 mede o tempo de verdade

    /** Roda os cinco cenários em sequência; cada um monta suas peças do zero, sem estado compartilhado. */
    public static void main(String[] args) throws Exception {
        gastoDuplo();
        idempotencia();
        frescorEOrcamento();
        foraDeOrdem();
        modoSombra();
    }

    // ------------------------------------------------------------------ 1
    /**
     * Cenário 1: as mesmas 50 transações simultâneas contra o ingênuo e contra a reserva
     * atômica. A política {@code soSaldo} não tem regras, para que só o saldo decida.
     */
    static void gastoDuplo() throws Exception {
        titulo("1. Gasto duplo: 50 transações de R$ 80,00 ao mesmo tempo numa conta com R$ 1.000,00");
        for (boolean ingenuo : new boolean[]{true, false}) { // primeira volta: antes; segunda: depois
            var armazem = new EmMemoria.Armazem();
            armazem.aceitar(snapshot("aurora", "ana-001", 100_000, Instant.now()));
            AvaliadorDeRisco avaliador = ingenuo ? new MotorIngenuo(armazem)
                    : motor(soSaldo(), armazem, new EmMemoria.LeitorFalso(RELOGIO), new EmMemoria.AuditoriaEmMemoria());
            List<Decisao> ds = emParalelo(50, i -> new PedidoDeDecisao("tx-" + i, "aurora", "ana-001", 8_000, "loja"), avaliador);
            long aprovadas = ds.stream().filter(d -> d instanceof Decisao.Aprovada).count();
            System.out.printf("  %-28s aprovadas: %2d  total aprovado: %-12s %s%n",
                    ingenuo ? "ingênuo (check-then-act)" : "com reserva atômica", aprovadas, Tipos.reais(aprovadas * 8_000),
                    aprovadas * 8_000 > 100_000 ? "<- aprovou mais do que a conta tem" : "ok, 12 x R$ 80 = R$ 960");
        }
    }

    // ------------------------------------------------------------------ 2
    /**
     * Cenário 2: cinco pedidos simultâneos com o mesmo idTransacao. A conta tem R$ 100 e cada
     * pedido é de R$ 60: sem idempotência, o primeiro reservaria e os outros seriam negados,
     * dando decisões diferentes para a mesma transação.
     */
    static void idempotencia() throws Exception {
        titulo("2. Idempotência: a API de pagamentos repete o mesmo pedido 5 vezes (timeouts)");
        var armazem = new EmMemoria.Armazem();
        armazem.aceitar(snapshot("aurora", "bruno-002", 10_000, Instant.now()));
        var motor = motor(soSaldo(), armazem, new EmMemoria.LeitorFalso(RELOGIO), new EmMemoria.AuditoriaEmMemoria());
        List<Decisao> ds = emParalelo(5, i -> new PedidoDeDecisao("tx-repetida", "aurora", "bruno-002", 6_000, "loja"), motor);
        long reservas = ds.stream().filter(d -> d instanceof Decisao.Aprovada a).map(d -> ((Decisao.Aprovada) d).idReserva()).distinct().count();
        System.out.printf("  5 pedidos, %d decisão distinta, %d reserva criada (sem idempotência seriam 5 tentativas de reservar R$ 60 de R$ 100)%n",
                ds.stream().map(Decisao::nome).distinct().count(), reservas);
    }

    // ------------------------------------------------------------------ 3
    /**
     * Cenário 3: o saldo guardado é de R$ 500 e o "de verdade" (o que o leitor falso devolve)
     * é de R$ 450. Se a decisão mostra R$ 450, releu; se mostra R$ 500, usou o guardado.
     * Cada caso é {descrição, idade do guardado, latência do conector, há saldo guardado?}.
     */
    static void frescorEOrcamento() {
        titulo("3. Frescor do dado e orçamento de leitura (300 ms)");
        var casos = List.of(
                new Object[]{"saldo de 10 min, conector responde em 50 ms", Duration.ofMinutes(10), Duration.ofMillis(50), true},
                new Object[]{"saldo de 10 min, conector lento (800 ms)", Duration.ofMinutes(10), Duration.ofMillis(800), true},
                new Object[]{"saldo de 40 min, conector lento", Duration.ofMinutes(40), Duration.ofMillis(800), true},
                new Object[]{"sem saldo nenhum, conector lento", Duration.ZERO, Duration.ofMillis(800), false});
        int n = 0;
        for (Object[] c : casos) {
            var armazem = new EmMemoria.Armazem();
            if ((boolean) c[3]) armazem.aceitar(snapshot("borealis", "ana-101", 50_000, Instant.now().minus((Duration) c[1])));
            var leitor = new EmMemoria.LeitorFalso(RELOGIO);
            leitor.latencia = (Duration) c[2];
            leitor.saldo = (b, conta) -> 45_000L; // o saldo "de verdade" agora
            var motor = motor(Politica.padrao(), armazem, leitor, new EmMemoria.AuditoriaEmMemoria());
            long t0 = System.nanoTime();
            Decisao d = motor.decidir(new PedidoDeDecisao("tx-f" + n++, "borealis", "ana-101", 20_000, "loja"));
            System.out.printf("  %-46s -> %-10s em %3d ms  %s%n", c[0], d.nome(), (System.nanoTime() - t0) / 1_000_000,
                    d.motivos().isEmpty() ? "" : d.motivos().getFirst().codigo() + ": " + d.motivos().getFirst().descricao());
        }
    }

    // ------------------------------------------------------------------ 4
    /** Cenário 4: a leitura das 10:00:03 chega depois da das 10:00:05 e precisa ser descartada. */
    static void foraDeOrdem() {
        titulo("4. Ingestão fora de ordem: a leitura das 10:00:05 chega antes da das 10:00:03");
        var armazem = new EmMemoria.Armazem();
        Instant base = Instant.parse("2027-01-04T13:00:00Z");
        armazem.aceitar(snapshot("cerrado", "eva-202", 60_000, base.plusSeconds(5)));
        boolean aceitouAVelha = armazem.aceitar(snapshot("cerrado", "eva-202", 75_000, base.plusSeconds(3)));
        System.out.printf("  aceitou a leitura atrasada? %s. Saldo guardado: %s (o mais recente, não o último a chegar)%n",
                aceitouAVelha ? "sim" : "não", Tipos.reais(armazem.ultimo("cerrado", "eva-202").orElseThrow().disponivelCentavos()));
    }

    // ------------------------------------------------------------------ 5
    /**
     * Cenário 5: a v1 (limite R$ 5.000) decide de verdade e a v2 (limite R$ 3.000) roda em
     * sombra. Os três valores acima de R$ 3.000 aparecem como divergências; a decisão
     * devolvida continua sendo a da v1.
     */
    static void modoSombra() {
        titulo("5. Modo sombra: a política v2 (limite de R$ 3.000) decide junto com a v1 (R$ 5.000), sem efeito");
        var armazem = new EmMemoria.Armazem();
        armazem.aceitar(snapshot("aurora", "carla-003", 2_500_000, Instant.now()));
        var auditoria = new EmMemoria.AuditoriaEmMemoria();
        var v1 = new Politica("v1", List.of(new Regra.LimitePorTransacao(500_000)), ModoDeFalha.REVISAO, Duration.ofMinutes(2), Duration.ofMillis(300));
        var v2 = new Politica("v2", List.of(new Regra.LimitePorTransacao(300_000)), ModoDeFalha.REVISAO, Duration.ofMinutes(2), Duration.ofMillis(300));
        var motor = new MotorDeRisco(v1, v2, armazem, new EmMemoria.LeitorFalso(RELOGIO), new Reservas(RELOGIO), auditoria, RELOGIO);
        long[] valores = {50_000, 120_000, 250_000, 320_000, 410_000, 90_000, 480_000, 30_000};
        for (int i = 0; i < valores.length; i++) {
            motor.decidir(new PedidoDeDecisao("tx-s" + i, "aurora", "carla-003", valores[i], "loja"));
        }
        long divergentes = auditoria.todos().stream().filter(Tipos.RegistroDeDecisao::divergiu).count();
        System.out.printf("  %d decisões, %d divergências. A v2 teria negado:%n", valores.length, divergentes);
        auditoria.todos().stream().filter(Tipos.RegistroDeDecisao::divergiu)
                .forEach(r -> System.out.printf("    %s %s (v1: %s)%n", r.pedido().idTransacao(), Tipos.reais(r.pedido().valorCentavos()), r.decisao().nome()));
        System.out.println("  Com esse relatório, o time de risco decide se a v2 vai para produção sabendo o custo.");
    }

    // ------------------------------------------------------------------ apoio

    /** Um MotorDeRisco sem desafiante, com reservas novas. */
    static MotorDeRisco motor(Politica p, EmMemoria.Armazem a, EmMemoria.LeitorFalso l, EmMemoria.AuditoriaEmMemoria au) {
        return new MotorDeRisco(p, null, a, l, new Reservas(RELOGIO), au, RELOGIO);
    }

    /** Política sem regras: só a reserva de saldo decide (isola o efeito do cenário). */
    static Politica soSaldo() {
        return new Politica("so-saldo", List.of(), ModoDeFalha.FECHADA, Duration.ofMinutes(2), Duration.ofMillis(300));
    }

    /** Um snapshot com id de evento derivado da data de leitura. */
    static SnapshotDeSaldo snapshot(String banco, String conta, long centavos, Instant lidoEm) {
        return new SnapshotDeSaldo("evt-" + lidoEm.toEpochMilli(), banco, conta, centavos, lidoEm);
    }

    /** Cria o i-ésimo pedido de uma rajada. */
    interface Fabrica {
        PedidoDeDecisao criar(int i);
    }

    /** Dispara n decisões em paralelo, uma virtual thread por decisão. */
    static List<Decisao> emParalelo(int n, Fabrica f, AvaliadorDeRisco a) throws Exception {
        // try-with-resources num ExecutorService (Java 19+): o close() espera todas as tarefas terminarem.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Decisao>> tarefas = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int k = i; // cópia "efetivamente final" de i, para a lambda poder usar
                tarefas.add(() -> a.decidir(f.criar(k)));
            }
            List<Decisao> out = new ArrayList<>();
            // invokeAll dispara todas de uma vez e espera; a ordem do resultado é a das tarefas.
            for (Future<Decisao> fu : executor.invokeAll(tarefas)) out.add(fu.get());
            return out;
        }
    }

    /** Linha em branco e título do cenário. */
    static void titulo(String t) {
        System.out.println();
        System.out.println(t);
    }
}

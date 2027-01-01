package exemplos.risco;

import exemplos.risco.adaptadores.EmMemoria;
import exemplos.risco.aplicacao.MotorDeRisco;
import exemplos.risco.aplicacao.Reservas;
import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Politica;
import exemplos.risco.dominio.Regra;
import exemplos.risco.dominio.Tipos.ModoDeFalha;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MotorDeRiscoTest {

    /** Relógio que o teste controla: o tempo só anda quando o teste manda. */
    static final class RelogioAjustavel extends Clock {
        Instant agora = Instant.parse("2027-01-04T13:00:00Z");

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return agora; }
        void avancar(Duration d) { agora = agora.plus(d); }
    }

    final RelogioAjustavel relogio = new RelogioAjustavel();
    final EmMemoria.Armazem armazem = new EmMemoria.Armazem();
    final EmMemoria.LeitorFalso leitor = new EmMemoria.LeitorFalso(relogio);
    final EmMemoria.AuditoriaEmMemoria auditoria = new EmMemoria.AuditoriaEmMemoria();

    MotorDeRisco motor(Politica p) {
        return new MotorDeRisco(p, null, armazem, leitor, new Reservas(relogio), auditoria, relogio);
    }

    static Politica politica(ModoDeFalha modo, Regra... regras) {
        return new Politica("teste", List.of(regras), modo, Duration.ofMinutes(2), Duration.ofMillis(50));
    }

    void saldo(long centavos, Instant lidoEm) {
        armazem.aceitar(new SnapshotDeSaldo("e-" + lidoEm, "aurora", "ana-001", centavos, lidoEm));
    }

    static PedidoDeDecisao pedido(String id, long centavos) {
        return new PedidoDeDecisao(id, "aurora", "ana-001", centavos, "loja");
    }

    @Test
    @DisplayName("nunca aprova mais do que o saldo, mesmo com 200 pedidos simultâneos")
    void semGastoDuplo() throws Exception {
        saldo(100_000, relogio.instant());
        var m = motor(politica(ModoDeFalha.FECHADA));
        var aprovadas = new ConcurrentLinkedQueue<Decisao>();
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                int k = i;
                ex.submit(() -> {
                    if (m.decidir(pedido("tx-" + k, 3_000)) instanceof Decisao.Aprovada a) aprovadas.add(a);
                });
            }
        }
        assertEquals(33, aprovadas.size()); // 33 x 30,00 = 990,00 <= 1.000,00
    }

    @Test
    @DisplayName("a mesma transação pedida duas vezes recebe a mesma decisão e reserva uma vez só")
    void idempotente() {
        saldo(10_000, relogio.instant());
        var m = motor(politica(ModoDeFalha.FECHADA));
        var primeira = assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("tx-1", 6_000)));
        var segunda = assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("tx-1", 6_000)));
        assertEquals(primeira.idReserva(), segunda.idReserva());
        assertInstanceOf(Decisao.Negada.class, m.decidir(pedido("tx-2", 6_000)));
    }

    @Test
    @DisplayName("encerrar a reserva devolve o saldo")
    void encerrarReserva() {
        saldo(10_000, relogio.instant());
        var m = motor(politica(ModoDeFalha.FECHADA));
        var a = assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("tx-1", 8_000)));
        assertInstanceOf(Decisao.Negada.class, m.decidir(pedido("tx-2", 8_000)));
        assertTrue(m.encerrarReserva(a.idReserva()));
        assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("tx-3", 8_000)));
    }

    @Test
    @DisplayName("sem dado e com falha fechada, nega; com revisão, manda para revisão")
    void modoDeFalha() {
        leitor.latencia = Duration.ofSeconds(1); // nunca responde dentro do orçamento
        var negada = assertInstanceOf(Decisao.Negada.class, motor(politica(ModoDeFalha.FECHADA)).decidir(pedido("a", 100)));
        assertEquals("SEM_DADO", negada.motivos().getFirst().codigo());
        assertInstanceOf(Decisao.EmRevisao.class, motor(politica(ModoDeFalha.REVISAO)).decidir(pedido("b", 100)));
    }

    @Test
    @DisplayName("saldo velho dispara leitura nova, e a leitura nova é usada")
    void releDadoVelho() {
        saldo(100_000, relogio.instant().minus(Duration.ofMinutes(10)));
        leitor.latencia = Duration.ZERO;
        leitor.saldo = (b, c) -> 1_000L; // agora a conta só tem R$ 10
        var d = motor(politica(ModoDeFalha.FECHADA)).decidir(pedido("tx", 5_000));
        assertInstanceOf(Decisao.Negada.class, d);
        assertEquals(1, leitor.chamadas.get());
    }

    @Test
    @DisplayName("regras: limite por transação nega, velocidade manda para revisão")
    void regras() {
        saldo(10_000_000, relogio.instant());
        var m = motor(politica(ModoDeFalha.FECHADA, new Regra.LimitePorTransacao(50_000), new Regra.Velocidade(2, Duration.ofMinutes(1))));
        assertInstanceOf(Decisao.Negada.class, m.decidir(pedido("grande", 60_000)));
        assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("p1", 100)));
        var revisao = assertInstanceOf(Decisao.EmRevisao.class, m.decidir(pedido("p2", 100)));
        assertEquals("VELOCIDADE", revisao.motivos().getFirst().codigo());
        relogio.avancar(Duration.ofMinutes(2)); // a janela passou
        saldo(10_000_000, relogio.instant());
        assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("p3", 100)));
    }

    @Test
    @DisplayName("o modo sombra registra divergência sem mudar a decisão")
    void sombra() {
        saldo(1_000_000, relogio.instant());
        var principal = politica(ModoDeFalha.FECHADA, new Regra.LimitePorTransacao(500_000));
        var candidata = politica(ModoDeFalha.FECHADA, new Regra.LimitePorTransacao(100_000));
        var m = new MotorDeRisco(principal, candidata, armazem, leitor, new Reservas(relogio), auditoria, relogio);
        assertInstanceOf(Decisao.Aprovada.class, m.decidir(pedido("tx", 200_000)));
        var registro = auditoria.todos().getFirst();
        assertTrue(registro.divergiu());
        assertInstanceOf(Decisao.Negada.class, registro.decisaoDesafiante());
    }

    @Test
    @DisplayName("snapshot atrasado não sobrescreve um mais novo")
    void foraDeOrdem() {
        Instant t = relogio.instant();
        assertTrue(armazem.aceitar(new SnapshotDeSaldo("1", "cerrado", "x", 500, t.plusSeconds(5))));
        assertFalse(armazem.aceitar(new SnapshotDeSaldo("2", "cerrado", "x", 900, t.plusSeconds(3))));
        assertEquals(500, armazem.ultimo("cerrado", "x").orElseThrow().disponivelCentavos());
    }
}

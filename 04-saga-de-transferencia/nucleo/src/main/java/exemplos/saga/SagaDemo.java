package exemplos.saga;

import exemplos.saga.Falsos.BancosFalsos;
import exemplos.saga.Falsos.LedgerFalso;
import exemplos.saga.Falsos.RiscoFalso;
import exemplos.saga.Orquestrador.RepositorioDeSagas;
import exemplos.saga.Transferencia.Estado;
import exemplos.saga.Transferencia.Pedido;

/**
 * Demo da saga de transferência: Ana manda R$ 200,00 da conta dela na Aurora para a conta
 * dela no Borealis.
 *
 * <pre>./mvnw -q -pl 04-saga-de-transferencia/nucleo compile exec:java</pre>
 */
public final class SagaDemo {

    static final Pedido PEDIDO = new Pedido("trf-001", "aurora", "ana-001", "borealis", "ana-101", 20_000);

    public static void main(String[] args) {
        caminhoFeliz();
        destinoRecusa();
        quedaNoMeio();
        ledgerForaDoAr();
    }

    static void caminhoFeliz() {
        titulo("1. Caminho feliz, com 2 falhas transitórias no crédito");
        var c = new Cenario();
        c.bancos.falhasNoCredito.set(2);
        Estado e = c.orquestrador().iniciar(PEDIDO);
        c.imprimir(e);
    }

    static void destinoRecusa() {
        titulo("2. A conta de destino recusa o crédito (falha definitiva antes do pivô)");
        var c = new Cenario();
        c.bancos.destinosRecusados.add("borealis/ana-101");
        Estado e = c.orquestrador().iniciar(PEDIDO);
        c.imprimir(e);
    }

    static void quedaNoMeio() {
        titulo("3. O processo morre logo depois do débito");
        var ing = new Cenario();
        var ingenua = new SagaIngenua(ing.risco, ing.bancos, ing.ledger);
        ingenua.cairDepoisDoDebito = true;
        try { ingenua.transferir(PEDIDO); } catch (Orquestrador.QuedaDoProcesso morreu) { /* kill -9 */ }
        System.out.printf("  ingênua: origem %s, destino %s -> R$ 200,00 sumiram e não há registro para retomar%n",
                reais(ing.bancos.saldo("aurora", "ana-001")), reais(ing.bancos.saldo("borealis", "ana-101")));

        var c = new Cenario();
        var o = c.orquestrador();
        o.cairDepoisDoPasso = 1; // depois do "debitar", antes de gravar o estado
        try { o.iniciar(PEDIDO); } catch (Orquestrador.QuedaDoProcesso morreu) { /* kill -9 */ }
        System.out.printf("  orquestrada, logo após a queda: origem %s, destino %s, saga %s no passo %d%n",
                reais(c.bancos.saldo("aurora", "ana-001")), reais(c.bancos.saldo("borealis", "ana-101")),
                c.sagas.buscar("trf-001").orElseThrow().status, c.sagas.buscar("trf-001").orElseThrow().proximoPasso);
        System.out.printf("  ao reiniciar, %d saga inacabada encontrada; retomando...%n", c.sagas.inacabadas().size());
        Estado e = c.orquestrador().retomar("trf-001");
        c.imprimir(e);
        System.out.printf("  operações nos bancos: %d (o débito repetido na retomada não debitou de novo: mesma chave)%n", c.bancos.operacoes.get());
    }

    static void ledgerForaDoAr() {
        titulo("4. O ledger fica fora do ar depois do crédito (depois do pivô)");
        var c = new Cenario();
        c.ledger.falhas.set(100);
        Estado e = c.orquestrador().iniciar(PEDIDO);
        System.out.printf("  saga %s, parada no passo %s. Nada é desfeito: o crédito já aconteceu.%n", e.status, e.proximoPasso);
        c.ledger.falhas.set(0);
        c.imprimir(c.orquestrador().retomar("trf-001"));
    }

    // ------------------------------------------------------------------ apoio

    static final class Cenario {
        final BancosFalsos bancos = new BancosFalsos();
        final RiscoFalso risco = new RiscoFalso();
        final LedgerFalso ledger = new LedgerFalso();
        final RepositorioDeSagas sagas = new RepositorioDeSagas();

        Cenario() {
            bancos.saldos.put("aurora/ana-001", 150_000L);
            bancos.saldos.put("borealis/ana-101", 50_000L);
        }

        Orquestrador orquestrador() {
            return new Orquestrador(risco, bancos, ledger, sagas, 3);
        }

        void imprimir(Estado e) {
            System.out.printf("  resultado: %s%s%n", e.status, e.motivoDaFalha == null ? "" : " (" + e.motivoDaFalha + ")");
            e.historico.forEach(h -> System.out.println("    - " + h));
            System.out.printf("  saldos: aurora/ana-001 %s, borealis/ana-101 %s; reservas abertas: %d; lançamentos no ledger: %d%n",
                    reais(bancos.saldo("aurora", "ana-001")), reais(bancos.saldo("borealis", "ana-101")),
                    risco.reservasAbertas.size(), ledger.lancamentos.size());
        }
    }

    static String reais(long c) {
        return "R$ %s,%02d".formatted("%,d".formatted(c / 100).replace(',', '.'), c % 100);
    }

    static void titulo(String t) {
        System.out.println();
        System.out.println(t);
    }
}

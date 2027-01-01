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
 * <p>Roda quatro cenários, cada um com bancos, Risk Engine e ledger novos ({@link Falsos}), e
 * imprime o histórico e os saldos. A saída é capturada em {@code docs/saidas/} e mostrada na
 * página {@code docs/04-saga-de-transferencia.html}; mudar um texto impresso aqui desatualiza
 * a página.
 *
 * <pre>./mvnw -q -pl 04-saga-de-transferencia/nucleo compile exec:java</pre>
 */
public final class SagaDemo {

    /** O pedido de todos os cenários: R$ 200,00 (20.000 centavos; o "_" separa milhares). */
    static final Pedido PEDIDO = new Pedido("trf-001", "aurora", "ana-001", "borealis", "ana-101", 20_000);

    /** Roda os quatro cenários em sequência. */
    public static void main(String[] args) {
        caminhoFeliz();
        destinoRecusa();
        quedaNoMeio();
        ledgerForaDoAr();
    }

    /** Cenário 1: o crédito falha duas vezes por indisponibilidade e o retry resolve. */
    static void caminhoFeliz() {
        titulo("1. Caminho feliz, com 2 falhas transitórias no crédito");
        var c = new Cenario(); // var: o compilador deduz o tipo (Cenario) pelo lado direito
        c.bancos.falhasNoCredito.set(2); // menos que as 3 tentativas do orquestrador: a terceira dá certo
        Estado e = c.orquestrador().iniciar(PEDIDO);
        c.imprimir(e);
    }

    /** Cenário 2: a conta de destino foi encerrada. Falha definitiva antes do pivô: compensa. */
    static void destinoRecusa() {
        titulo("2. A conta de destino recusa o crédito (falha definitiva antes do pivô)");
        var c = new Cenario();
        c.bancos.destinosRecusados.add("borealis/ana-101");
        Estado e = c.orquestrador().iniciar(PEDIDO);
        c.imprimir(e);
    }

    /**
     * Cenário 3: o processo morre logo depois do débito, nas duas versões. A ingênua perde o
     * dinheiro sem deixar rastro; a orquestrada deixa o estado gravado e um segundo
     * orquestrador (o "processo reiniciado") termina a saga sem debitar de novo.
     */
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
        // O repositório ainda diz "próximo passo = 1 (debitar)": o débito aconteceu, mas o
        // registro dele não. A retomada vai repetir o débito, e a chave impede o efeito dobrado.
        System.out.printf("  orquestrada, logo após a queda: origem %s, destino %s, saga %s no passo %d%n",
                reais(c.bancos.saldo("aurora", "ana-001")), reais(c.bancos.saldo("borealis", "ana-101")),
                c.sagas.buscar("trf-001").orElseThrow().status, c.sagas.buscar("trf-001").orElseThrow().proximoPasso);
        System.out.printf("  ao reiniciar, %d saga inacabada encontrada; retomando...%n", c.sagas.inacabadas().size());
        // Um orquestrador NOVO, com o mesmo repositório: é o processo que subiu de novo.
        Estado e = c.orquestrador().retomar("trf-001");
        c.imprimir(e);
        // 2 = um débito e um crédito. Se a chave não funcionasse, seriam 3 (dois débitos).
        System.out.printf("  operações nos bancos: %d (o débito repetido na retomada não debitou de novo: mesma chave)%n", c.bancos.operacoes.get());
    }

    /**
     * Cenário 4: o ledger fica fora do ar depois do crédito. Como o pivô já passou, a saga não
     * compensa: para EM_ANDAMENTO e, quando o ledger volta, a retomada conclui.
     */
    static void ledgerForaDoAr() {
        titulo("4. O ledger fica fora do ar depois do crédito (depois do pivô)");
        var c = new Cenario();
        c.ledger.falhas.set(100); // bem mais que as 6 tentativas de um passo repetível
        Estado e = c.orquestrador().iniciar(PEDIDO);
        System.out.printf("  saga %s, parada no passo %s. Nada é desfeito: o crédito já aconteceu.%n", e.status, e.proximoPasso);
        c.ledger.falhas.set(0); // o ledger "volta"
        c.imprimir(c.orquestrador().retomar("trf-001"));
    }

    // ------------------------------------------------------------------ apoio

    /**
     * Um mundo novo para cada cenário: Ana com R$ 1.500,00 na Aurora e R$ 500,00 no Borealis.
     * A soma (R$ 2.000,00) é o invariante: em qualquer resultado correto, ela não muda.
     */
    static final class Cenario {
        final BancosFalsos bancos = new BancosFalsos();
        final RiscoFalso risco = new RiscoFalso();
        final LedgerFalso ledger = new LedgerFalso();
        final RepositorioDeSagas sagas = new RepositorioDeSagas();

        Cenario() {
            bancos.saldos.put("aurora/ana-001", 150_000L);
            bancos.saldos.put("borealis/ana-101", 50_000L);
        }

        /** Um orquestrador sobre este mundo, com 3 tentativas por passo. */
        Orquestrador orquestrador() {
            return new Orquestrador(risco, bancos, ledger, sagas, 3);
        }

        /** Imprime status, histórico e saldos de um resultado. */
        void imprimir(Estado e) {
            System.out.printf("  resultado: %s%s%n", e.status, e.motivoDaFalha == null ? "" : " (" + e.motivoDaFalha + ")");
            e.historico.forEach(h -> System.out.println("    - " + h));
            System.out.printf("  saldos: aurora/ana-001 %s, borealis/ana-101 %s; reservas abertas: %d; lançamentos no ledger: %d%n",
                    reais(bancos.saldo("aurora", "ana-001")), reais(bancos.saldo("borealis", "ana-101")),
                    risco.reservasAbertas.size(), ledger.lancamentos.size());
        }
    }

    /** Formata centavos como reais: 130000 vira "R$ 1.300,00". */
    static String reais(long c) {
        return "R$ %s,%02d".formatted("%,d".formatted(c / 100).replace(',', '.'), c % 100);
    }

    /** Linha em branco e o título do cenário. */
    static void titulo(String t) {
        System.out.println();
        System.out.println(t);
    }
}

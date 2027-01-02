package exemplos.saga;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.FalhaDefinitiva;
import exemplos.saga.Portas.FalhaTransitoria;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Implementações falsas das portas (veja {@link Portas}), idempotentes pela chave e com falhas
 * programáveis. Fazem o papel dos bancos, da Risk Engine e do ledger de verdade, mas em memória,
 * para que a demo e os testes rodem sem rede.
 *
 * <p>Quem usa: {@link SagaDemo}, {@code OrquestradorTest} e também os testes e a demo do módulo
 * app-temporal (por isso são públicas). O ponto mais importante delas é imitar o que um serviço
 * idempotente de verdade faz: se a mesma chave chega duas vezes, o efeito não se repete e a
 * resposta é a mesma da primeira vez. É essa propriedade que torna seguro repetir um passo da
 * saga depois de uma queda.
 *
 * <p>Os mapas são {@code ConcurrentHashMap} porque, no app-temporal, as atividades rodam em
 * threads do worker do Temporal, não na thread de quem montou o cenário.
 */
public final class Falsos {
    private Falsos() {}

    /**
     * Os bancos (Aurora, Borealis...) num objeto só. Cada conta é identificada por
     * {@code "banco/conta"}, por exemplo {@code "aurora/ana-001"}; os saldos estão em centavos.
     */
    public static final class BancosFalsos implements Bancos {
        /** Saldo de cada conta, em centavos. Público para a demo e os testes montarem e conferirem. */
        public final Map<String, Long> saldos = new ConcurrentHashMap<>();
        private final Map<String, String> feitos = new ConcurrentHashMap<>(); // chave -> id da operação (ou ANULADA)
        private final Map<String, String> estornos = new ConcurrentHashMap<>(); // chave do estorno -> resultado
        /** Marca de uma chave que um estorno ou uma consulta anulou antes de a operação chegar. */
        private static final String ANULADA = "anulada";
        private final Map<String, Object[]> debitos = new ConcurrentHashMap<>(); // id -> {conta, centavos}
        /** Contas de destino que recusam crédito (conta encerrada, por exemplo). */
        public final Set<String> destinosRecusados = ConcurrentHashMap.newKeySet();
        /** Quantas falhas transitórias o próximo crédito sofre antes de funcionar. */
        public final AtomicInteger falhasNoCredito = new AtomicInteger();
        /**
         * Falha ambígua: quantas chamadas de débito executam o débito e depois "perdem a resposta"
         * (timeout na volta). Para quem chamou, é uma {@link FalhaTransitoria} igual a qualquer
         * outra; só que, desta vez, o dinheiro saiu da conta.
         */
        public final AtomicInteger respostasPerdidasNoDebito = new AtomicInteger();
        /** O mesmo para o crédito: o banco de destino credita e a resposta se perde no caminho. */
        public final AtomicInteger respostasPerdidasNoCredito = new AtomicInteger();
        /**
         * Quantas operações mudaram saldo de verdade. Repetições com a mesma chave não contam:
         * é o número que a demo usa para provar que o débito repetido não debitou de novo.
         */
        public final AtomicInteger operacoes = new AtomicInteger();
        private final AtomicInteger seq = new AtomicInteger(); // gera os ids deb-1, cre-2, est-3...

        /**
         * Debita a conta. {@code computeIfAbsent} só executa a função se a chave ainda não
         * existe no mapa e guarda o resultado: a segunda chamada com a mesma chave devolve o id
         * da primeira, sem mexer no saldo. Se a função lança exceção (saldo insuficiente), nada
         * é guardado, e uma nova tentativa é avaliada do zero.
         */
        @Override
        public String debitar(String chave, String banco, String conta, long centavos) {
            String feito = feitos.computeIfAbsent(chave, k -> {
                String c = banco + "/" + conta;
                long saldo = saldos.getOrDefault(c, 0L);
                if (saldo < centavos) throw new FalhaDefinitiva("saldo insuficiente em " + c);
                saldos.put(c, saldo - centavos);
                operacoes.incrementAndGet();
                String id = "deb-" + seq.incrementAndGet();
                debitos.put(id, new Object[]{c, centavos}); // guardado para o estorno saber o que devolver
                return id;
            });
            if (ANULADA.equals(feito)) throw new FalhaDefinitiva("débito recusado: a chave " + chave + " foi anulada por um estorno");
            perderRespostaSeProgramado(respostasPerdidasNoDebito, "débito");
            return feito;
        }

        // <regiao estorno-pela-chave>
        /**
         * Devolve à conta de origem o valor do débito feito com {@code chaveDoDebito}. Idempotente
         * pela chave do estorno: estornar duas vezes devolve o dinheiro uma vez só.
         *
         * <p>{@code putIfAbsent} é atômico: ou encontra o débito (e devolve o id dele), ou grava
         * ANULADA no lugar, numa operação só. Não há janela em que um débito atrasado consiga
         * entrar entre "não achei o débito" e "anulei a chave".
         */
        @Override
        public void estornar(String chave, String banco, String chaveDoDebito) {
            estornos.computeIfAbsent(chave, k -> {
                String idDebito = feitos.putIfAbsent(chaveDoDebito, ANULADA);
                if (idDebito == null || ANULADA.equals(idDebito)) return "nada-a-estornar";
                Object[] d = debitos.get(idDebito);
                saldos.merge((String) d[0], (Long) d[1], Long::sum); // merge: soma ao saldo que já existe
                operacoes.incrementAndGet();
                return "est-" + seq.incrementAndGet();
            });
        }

        /** Consulta pela chave; se a operação não existe, anula a chave (veja {@link Bancos#consultar}). */
        @Override
        public Optional<String> consultar(String banco, String chave) {
            String id = feitos.putIfAbsent(chave, ANULADA);
            return id == null || ANULADA.equals(id) ? Optional.empty() : Optional.of(id);
        }
        // </regiao estorno-pela-chave>

        /**
         * Credita a conta de destino. As duas falhas programáveis vêm antes da checagem de
         * idempotência, de propósito: simulam o banco recusando (definitiva) ou fora do ar
         * (transitória) antes de fazer qualquer coisa, ou seja, sem crédito feito.
         */
        @Override
        public String creditar(String chave, String banco, String conta, long centavos) {
            String c = banco + "/" + conta;
            if (destinosRecusados.contains(c)) throw new FalhaDefinitiva("conta de destino recusou o crédito: " + c);
            // getAndUpdate devolve o valor antigo e grava o novo de forma atômica: cada chamada
            // "gasta" uma falha programada, sem descer abaixo de zero.
            if (falhasNoCredito.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new FalhaTransitoria("banco de destino indisponível");
            String feito = feitos.computeIfAbsent(chave, k -> {
                saldos.merge(c, centavos, Long::sum);
                operacoes.incrementAndGet();
                return "cre-" + seq.incrementAndGet();
            });
            if (ANULADA.equals(feito)) throw new FalhaDefinitiva("crédito recusado: a chave " + chave + " foi anulada por uma consulta");
            perderRespostaSeProgramado(respostasPerdidasNoCredito, "crédito");
            return feito;
        }

        /**
         * Chamado DEPOIS de o efeito acontecer: se ainda há respostas a perder, quem chamou recebe
         * um timeout, embora o banco tenha executado. É a falha ambígua, a mais perigosa numa saga.
         */
        private static void perderRespostaSeProgramado(AtomicInteger contador, String operacao) {
            if (contador.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new FalhaTransitoria("timeout: o " + operacao + " foi feito, mas a resposta se perdeu");
            }
        }

        /** Saldo atual da conta, em centavos (0 se a conta não existe). */
        public long saldo(String banco, String conta) {
            return saldos.getOrDefault(banco + "/" + conta, 0L);
        }
    }

    /**
     * A Risk Engine (exemplo 02) reduzida ao que a saga usa: abrir uma reserva de saldo e
     * liberá-la. A reserva "segura" o valor enquanto a transferência não termina, para que
     * outra compra não gaste o mesmo dinheiro nesse meio tempo.
     */
    public static final class RiscoFalso implements Risco {
        /** Ids das reservas ainda abertas. Os testes conferem que fica vazio no fim. */
        public final Set<String> reservasAbertas = ConcurrentHashMap.newKeySet();
        private final Map<String, String> porChave = new ConcurrentHashMap<>();

        /** Abre uma reserva; a mesma chave devolve a mesma reserva, sem abrir outra. */
        @Override
        public String reservar(String chave, String banco, String conta, long centavos) {
            return porChave.computeIfAbsent(chave, k -> {
                String id = "rsv-" + (porChave.size() + 1);
                reservasAbertas.add(id);
                return id;
            });
        }

        /**
         * Libera (ou encerra) a reserva. Idempotente pela natureza da operação: remover de um
         * conjunto algo que já não está lá não faz nada, então a chave nem precisa ser guardada.
         */
        @Override
        public void liberar(String chave, String idReserva) {
            reservasAbertas.remove(idReserva);
        }
    }

    /** O ledger (exemplo 05): guarda um lançamento por chave, com falhas transitórias programáveis. */
    public static final class LedgerFalso implements Ledger {
        /** Lançamentos feitos: chave -> valor em centavos. Um por transferência, nunca dois. */
        public final Map<String, Long> lancamentos = new ConcurrentHashMap<>();
        /** Falhas transitórias antes de aceitar. */
        public final AtomicInteger falhas = new AtomicInteger();

        /** Grava o lançamento; {@code putIfAbsent} ignora a repetição da mesma chave. */
        @Override
        public void lancar(String chave, String contaDebito, String contaCredito, long centavos) {
            if (falhas.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new FalhaTransitoria("ledger fora do ar");
            lancamentos.putIfAbsent(chave, centavos);
        }
    }
}

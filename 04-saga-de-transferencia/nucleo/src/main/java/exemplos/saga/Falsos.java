package exemplos.saga;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.FalhaDefinitiva;
import exemplos.saga.Portas.FalhaTransitoria;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Implementações falsas das portas, idempotentes pela chave e com falhas programáveis.
 * Usadas pela demo, pelos testes deste módulo e pelos testes do app-temporal.
 */
public final class Falsos {
    private Falsos() {}

    public static final class BancosFalsos implements Bancos {
        public final Map<String, Long> saldos = new ConcurrentHashMap<>();
        private final Map<String, String> feitos = new ConcurrentHashMap<>(); // chave -> id da operação
        private final Map<String, Object[]> debitos = new ConcurrentHashMap<>(); // id -> {conta, centavos}
        /** Contas de destino que recusam crédito (conta encerrada, por exemplo). */
        public final Set<String> destinosRecusados = ConcurrentHashMap.newKeySet();
        /** Quantas falhas transitórias o próximo crédito sofre antes de funcionar. */
        public final AtomicInteger falhasNoCredito = new AtomicInteger();
        public final AtomicInteger operacoes = new AtomicInteger();
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public String debitar(String chave, String banco, String conta, long centavos) {
            return feitos.computeIfAbsent(chave, k -> {
                String c = banco + "/" + conta;
                long saldo = saldos.getOrDefault(c, 0L);
                if (saldo < centavos) throw new FalhaDefinitiva("saldo insuficiente em " + c);
                saldos.put(c, saldo - centavos);
                operacoes.incrementAndGet();
                String id = "deb-" + seq.incrementAndGet();
                debitos.put(id, new Object[]{c, centavos});
                return id;
            });
        }

        @Override
        public void estornar(String chave, String banco, String idOperacao) {
            feitos.computeIfAbsent(chave, k -> {
                Object[] d = debitos.get(idOperacao);
                saldos.merge((String) d[0], (Long) d[1], Long::sum);
                operacoes.incrementAndGet();
                return "est-" + seq.incrementAndGet();
            });
        }

        @Override
        public String creditar(String chave, String banco, String conta, long centavos) {
            String c = banco + "/" + conta;
            if (destinosRecusados.contains(c)) throw new FalhaDefinitiva("conta de destino recusou o crédito: " + c);
            if (falhasNoCredito.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new FalhaTransitoria("banco de destino indisponível");
            return feitos.computeIfAbsent(chave, k -> {
                saldos.merge(c, centavos, Long::sum);
                operacoes.incrementAndGet();
                return "cre-" + seq.incrementAndGet();
            });
        }

        public long saldo(String banco, String conta) {
            return saldos.getOrDefault(banco + "/" + conta, 0L);
        }
    }

    public static final class RiscoFalso implements Risco {
        public final Set<String> reservasAbertas = ConcurrentHashMap.newKeySet();
        private final Map<String, String> porChave = new ConcurrentHashMap<>();

        @Override
        public String reservar(String chave, String banco, String conta, long centavos) {
            return porChave.computeIfAbsent(chave, k -> {
                String id = "rsv-" + (porChave.size() + 1);
                reservasAbertas.add(id);
                return id;
            });
        }

        @Override
        public void liberar(String chave, String idReserva) {
            reservasAbertas.remove(idReserva);
        }
    }

    public static final class LedgerFalso implements Ledger {
        public final Map<String, Long> lancamentos = new ConcurrentHashMap<>();
        /** Falhas transitórias antes de aceitar. */
        public final AtomicInteger falhas = new AtomicInteger();

        @Override
        public void lancar(String chave, String contaDebito, String contaCredito, long centavos) {
            if (falhas.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new FalhaTransitoria("ledger fora do ar");
            lancamentos.putIfAbsent(chave, centavos);
        }
    }
}

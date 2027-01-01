// Papel no exemplo: implementações em memória das portas de aplicacao/Portas (armazém de
// saldos, auditoria e um leitor de saldo falso). Usadas pela demo, pelos testes e pelo
// RiskEngineApp; trocar por Postgres ou Redis é escrever outra classe com a mesma interface.
package exemplos.risco.adaptadores;

import exemplos.risco.aplicacao.Portas.ArmazemDeSaldos;
import exemplos.risco.aplicacao.Portas.Auditoria;
import exemplos.risco.aplicacao.Portas.LeitorDeSaldo;
import exemplos.risco.dominio.Tipos.RegistroDeDecisao;
import exemplos.risco.dominio.Tipos.SnapshotDeSaldo;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/** Adaptadores em memória: servem para a demo, para os testes e para rodar sem infraestrutura. */
public final class EmMemoria {
    private EmMemoria() {}

    // <regiao armazem>
    /**
     * Guarda o último snapshot de cada conta. A ingestão é assíncrona e pode entregar fora de
     * ordem (o conector publicou a leitura das 10:00:05 e depois a das 10:00:03, que ficou
     * presa num retry). Por isso só aceitamos um snapshot mais novo do que o que já temos:
     * "o último que chegou" não é "o mais recente".
     */
    public static final class Armazem implements ArmazemDeSaldos {
        private final Map<String, SnapshotDeSaldo> porConta = new ConcurrentHashMap<>();
        // AtomicInteger: contador que várias threads incrementam sem perder contagem.
        public final AtomicInteger descartados = new AtomicInteger();

        @Override
        public boolean aceitar(SnapshotDeSaldo novo) {
            boolean[] aceito = new boolean[1];
            // compute: comparar com o atual e substituir é um passo só. Com get + put soltos, duas
            // ingestões simultâneas poderiam deixar a mais velha por último.
            porConta.compute(novo.chaveDaConta(), (k, atual) -> {
                if (atual != null && !novo.lidoEm().isAfter(atual.lidoEm())) {
                    return atual; // duplicado ou fora de ordem: fica o que já temos
                }
                aceito[0] = true;
                return novo;
            });
            if (!aceito[0]) descartados.incrementAndGet();
            return aceito[0];
        }

        @Override
        public Optional<SnapshotDeSaldo> ultimo(String banco, String conta) {
            return Optional.ofNullable(porConta.get(banco + "/" + conta));
        }
    }
    // </regiao armazem>

    /**
     * Auditoria em memória, só de acréscimo. Em produção seria uma tabela sem UPDATE nem
     * DELETE (ou um tópico compactado nunca), guardada pelo prazo que a regulação pedir.
     */
    public static final class AuditoriaEmMemoria implements Auditoria {
        // CopyOnWriteArrayList: cada escrita copia a lista, então ler enquanto outra thread
        // escreve é seguro. Caro para escrever muito, mas serve para o exemplo.
        private final List<RegistroDeDecisao> registros = new CopyOnWriteArrayList<>();

        @Override
        public void registrar(RegistroDeDecisao r) {
            registros.add(r);
        }

        @Override
        public List<RegistroDeDecisao> daConta(String banco, String conta) {
            return registros.stream().filter(r -> r.pedido().banco().equals(banco) && r.pedido().conta().equals(conta)).toList();
        }

        @Override
        public List<RegistroDeDecisao> todos() {
            return List.copyOf(registros);
        }
    }

    /**
     * Leitor de saldo falso, com latência configurável. Simula o conector: a função decide o
     * saldo, e a latência decide se a resposta chega dentro do orçamento.
     */
    public static final class LeitorFalso implements LeitorDeSaldo {
        private final Clock relogio;
        // volatile: a mudança feita pelo teste numa thread é vista pelas virtual threads que chamam lerAgora.
        public volatile Duration latencia = Duration.ofMillis(50);
        // (banco, conta) -> saldo em centavos; null quer dizer "o banco não tem essa conta".
        public volatile BiFunction<String, String, Long> saldo = (b, c) -> null;
        public final AtomicInteger chamadas = new AtomicInteger(); // os testes conferem se houve releitura

        /** O relógio carimba o {@code lidoEm} das leituras: no teste, é o relógio ajustável. */
        public LeitorFalso(Clock relogio) {
            this.relogio = relogio;
        }

        @Override
        public Optional<SnapshotDeSaldo> lerAgora(String banco, String conta, Duration orcamento) {
            chamadas.incrementAndGet();
            // Imita o timeout de um cliente HTTP: se a resposta demoraria mais que o orçamento,
            // espera só o orçamento e desiste. Quem chamou esperou 300 ms, não 800.
            if (latencia.compareTo(orcamento) > 0) {
                dormir(orcamento); // esperou o orçamento inteiro e desistiu
                return Optional.empty();
            }
            dormir(latencia);
            Long v = saldo.apply(banco, conta);
            return v == null ? Optional.empty()
                    : Optional.of(new SnapshotDeSaldo("leitura-direta", banco, conta, v, relogio.instant()));
        }

        /** Espera sem propagar a interrupção como exceção, mas sem engoli-la (restaura a marca). */
        private static void dormir(Duration d) {
            try {
                Thread.sleep(d);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

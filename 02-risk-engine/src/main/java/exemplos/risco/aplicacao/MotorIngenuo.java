package exemplos.risco.aplicacao;

import exemplos.risco.aplicacao.Portas.ArmazemDeSaldos;
import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Tipos.Motivo;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// <regiao ingenuo>
/**
 * A versão "antes". Até desconta o que já aprovou, e usa um ConcurrentHashMap, então parece
 * segura. Não é: checar e gravar são dois passos separados ("check-then-act"). Duas transações
 * simultâneas leem o mesmo valor comprometido, as duas passam na checagem e as duas gravam.
 * Uma coleção thread-safe protege cada operação isolada, não a sequência delas.
 *
 * <p>Os outros defeitos: não olha a idade do saldo (aprova com base no saldo de ontem), não
 * é idempotente (a mesma transação pedida duas vezes reserva duas vezes) e não explica nada.
 */
public final class MotorIngenuo implements AvaliadorDeRisco {

    private final ArmazemDeSaldos armazem;
    private final Map<String, Long> comprometido = new ConcurrentHashMap<>();

    public MotorIngenuo(ArmazemDeSaldos armazem) {
        this.armazem = armazem;
    }

    @Override
    public Decisao decidir(PedidoDeDecisao p) {
        var saldo = armazem.ultimo(p.banco(), p.conta());
        if (saldo.isEmpty()) {
            return new Decisao.Negada(p.idTransacao(), List.of(new Motivo("NEGADO", "")));
        }
        long jaComprometido = comprometido.getOrDefault(p.chaveDaConta(), 0L);          // 1. lê
        if (saldo.get().disponivelCentavos() - jaComprometido < p.valorCentavos()) {     // 2. checa
            return new Decisao.Negada(p.idTransacao(), List.of(new Motivo("NEGADO", "")));
        }
        gravarNoBanco();                                                                  // (um I/O qualquer)
        comprometido.put(p.chaveDaConta(), jaComprometido + p.valorCentavos());          // 3. grava
        return new Decisao.Aprovada(p.idTransacao(), null, List.of());
    }

    /** Simula a escrita num banco de dados: é no intervalo entre ler e gravar que a corrida acontece. */
    private static void gravarNoBanco() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
// </regiao ingenuo>

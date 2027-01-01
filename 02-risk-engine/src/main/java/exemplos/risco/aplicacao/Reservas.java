package exemplos.risco.aplicacao;

import exemplos.risco.dominio.Tipos.Reserva;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// <regiao reservas>
/**
 * Reservas de saldo (holds). O saldo que o banco informou não é o saldo que se pode gastar:
 * dele é preciso tirar o que já foi aprovado e ainda não foi debitado no banco.
 *
 * <p>O problema que esta classe resolve é o gasto duplo: a conta tem R$ 100, chegam duas
 * transações de R$ 80 ao mesmo tempo, as duas leem "R$ 100" e as duas são aprovadas. A
 * solução é fazer a checagem e a reserva numa única operação atômica por conta.
 *
 * <p>Aqui, a atomicidade vem do {@link ConcurrentHashMap#compute}: o Java garante que a
 * função roda com exclusividade para aquela chave, sem travar as outras contas. Com vários
 * processos da Risk Engine, o mesmo papel seria de um {@code UPDATE ... WHERE disponivel >= ?}
 * no Postgres ou de um script atômico no Redis: a ideia é a mesma, muda onde mora a trava.
 */
public final class Reservas {

    private final Map<String, List<Reserva>> porConta = new ConcurrentHashMap<>();
    private final Map<String, Reserva> porId = new ConcurrentHashMap<>();
    private final Clock relogio;

    public Reservas(Clock relogio) {
        this.relogio = relogio;
    }

    /**
     * Reserva {@code centavos} se o saldo do banco menos as reservas abertas comportar.
     * Checagem e reserva acontecem juntas, dentro do {@code compute}.
     */
    public Optional<Reserva> reservarSeCouber(String chaveDaConta, String idTransacao, long centavos, long saldoDoBanco) {
        Reserva[] criada = new Reserva[1];
        porConta.compute(chaveDaConta, (chave, abertas) -> {
            List<Reserva> lista = abertas == null ? new ArrayList<>() : abertas;
            long comprometido = lista.stream().mapToLong(Reserva::centavos).sum();
            if (saldoDoBanco - comprometido >= centavos) {
                Reserva r = new Reserva(UUID.randomUUID().toString(), chave, idTransacao, centavos, relogio.instant());
                lista.add(r);
                criada[0] = r;
            }
            return lista;
        });
        if (criada[0] != null) {
            porId.put(criada[0].id(), criada[0]);
        }
        return Optional.ofNullable(criada[0]);
    }

    /**
     * Encerra a reserva. Chamado quando o pagamento liquidou (o débito já aparece no banco)
     * ou quando falhou (o dinheiro volta a ficar disponível). Nos dois casos a reserva sai.
     */
    public boolean encerrar(String idReserva) {
        Reserva r = porId.remove(idReserva);
        if (r == null) {
            return false;
        }
        porConta.computeIfPresent(r.chaveDaConta(), (chave, lista) -> {
            lista.removeIf(x -> x.id().equals(idReserva));
            return lista;
        });
        return true;
    }

    public long comprometido(String chaveDaConta) {
        // Lê por dentro do computeIfPresent para não ver a lista no meio de uma alteração.
        long[] total = new long[1];
        porConta.computeIfPresent(chaveDaConta, (chave, lista) -> {
            total[0] = lista.stream().mapToLong(Reserva::centavos).sum();
            return lista;
        });
        return total[0];
    }
}
// </regiao reservas>

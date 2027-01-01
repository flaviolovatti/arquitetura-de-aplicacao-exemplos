// Papel no exemplo: a reserva atômica de saldo, o "depois" do gasto duplo. O MotorDeRisco
// chama reservarSeCouber quando todas as regras passaram; a rota HTTP de encerramento chama
// encerrar (via MotorDeRisco.encerrarReserva) quando a API de pagamentos avisa que o
// pagamento terminou. Os tipos Reserva vêm de dominio/Tipos.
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

    // "banco/conta" -> reservas abertas. A lista (ArrayList, não thread-safe) só é lida ou
    // alterada dentro de compute/computeIfPresent, que dão exclusividade por chave.
    private final Map<String, List<Reserva>> porConta = new ConcurrentHashMap<>();
    // id da reserva -> reserva, para achar a conta na hora de encerrar.
    private final Map<String, Reserva> porId = new ConcurrentHashMap<>();
    private final Clock relogio;

    /** O relógio marca {@code criadaEm}, que um exercício usa para expirar reservas esquecidas. */
    public Reservas(Clock relogio) {
        this.relogio = relogio;
    }

    /**
     * Reserva {@code centavos} se o saldo do banco menos as reservas abertas comportar.
     * Checagem e reserva acontecem juntas, dentro do {@code compute}.
     */
    public Optional<Reserva> reservarSeCouber(String chaveDaConta, String idTransacao, long centavos, long saldoDoBanco) {
        // Array de uma posição: a lambda não pode atribuir a uma variável local, então o
        // resultado sai por dentro do array.
        Reserva[] criada = new Reserva[1];
        // compute: enquanto esta função roda, nenhuma outra thread roda compute na mesma chave.
        // Ler o comprometido, comparar e acrescentar a reserva viram um passo só.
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
        // Fora do compute: por um instante a reserva já conta no saldo mas ainda não é achável
        // pelo id. Não afeta a checagem de saldo, que só olha porConta.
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
        // remove é atômico: se dois avisos de encerramento chegam juntos, só um recebe a
        // reserva; o outro vê null e devolve false (vira 404, que a API de pagamentos trata
        // como "já encerrada"). Encerrar duas vezes nunca devolve saldo duas vezes.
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

    /** Quanto da conta já está prometido a reservas abertas, em centavos (0 se não há nenhuma). */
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

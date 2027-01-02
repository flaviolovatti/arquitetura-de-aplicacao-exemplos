package exemplos.saga;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;
import exemplos.saga.Transferencia.Pedido;

// Papel deste arquivo: o "código antes" do exemplo. Usa as mesmas Portas que o Orquestrador,
// mas sem estado gravado e sem chaves estáveis. A SagaDemo roda as duas versões no cenário 3
// (queda logo depois do débito) para comparar o que sobra de cada uma.

// <regiao ingenua>
/**
 * A versão "antes": chama os passos em sequência e, se der erro, tenta desfazer num catch.
 * Funciona enquanto o processo não morre. O estado da saga vive só nas variáveis locais;
 * se o processo cair entre o débito e o crédito (deploy, OOM, máquina reciclada), o dinheiro
 * saiu da origem, não chegou ao destino, e não sobra nenhum registro para alguém retomar.
 * Também não há idempotência: repetir a chamada inteira debita de novo.
 */
public final class SagaIngenua {

    private final Risco risco;
    private final Bancos bancos;
    private final Ledger ledger;
    /** Para a demo: se verdadeiro, o "processo morre" logo depois do débito. */
    public volatile boolean cairDepoisDoDebito;

    /** Recebe as mesmas portas do Orquestrador, mas nenhum repositório: não há o que gravar. */
    public SagaIngenua(Risco risco, Bancos bancos, Ledger ledger) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
    }

    /** Reserva, debita, credita e lança, nessa ordem, tudo dentro desta chamada. */
    public void transferir(Pedido p) {
        // Cada chamada usa um UUID aleatório como "chave": é o mesmo que não ter chave, porque
        // uma repetição nunca reaproveita a chave anterior e o banco executa tudo de novo.
        String reserva = risco.reservar(java.util.UUID.randomUUID().toString(), p.bancoOrigem(), p.contaOrigem(), p.centavos());
        String debito = java.util.UUID.randomUUID().toString(); // a chave do débito: só nesta variável
        bancos.debitar(debito, p.bancoOrigem(), p.contaOrigem(), p.centavos());
        if (cairDepoisDoDebito) throw new Orquestrador.QuedaDoProcesso();
        try {
            bancos.creditar(java.util.UUID.randomUUID().toString(), p.bancoDestino(), p.contaDestino(), p.centavos());
        } catch (RuntimeException e) {
            // O "desfazer" só existe enquanto esta thread está viva. Se o estorno falhar, ninguém
            // tenta de novo e a reserva também fica aberta para sempre.
            bancos.estornar(java.util.UUID.randomUUID().toString(), p.bancoOrigem(), debito);
            risco.liberar(java.util.UUID.randomUUID().toString(), reserva);
            throw e;
        }
        // Se o ledger estiver fora do ar, a exceção sobe: o dinheiro já mudou de banco, mas o
        // lançamento nunca é feito, e a reserva nunca é encerrada (não há passo para isso aqui).
        ledger.lancar(java.util.UUID.randomUUID().toString(), p.contaOrigem(), p.contaDestino(), p.centavos());
    }
}
// </regiao ingenua>

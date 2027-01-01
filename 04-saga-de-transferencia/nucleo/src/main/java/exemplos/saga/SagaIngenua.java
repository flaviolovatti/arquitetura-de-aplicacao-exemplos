package exemplos.saga;

import exemplos.saga.Portas.Bancos;
import exemplos.saga.Portas.Ledger;
import exemplos.saga.Portas.Risco;
import exemplos.saga.Transferencia.Pedido;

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
    public volatile boolean cairDepoisDoDebito;

    public SagaIngenua(Risco risco, Bancos bancos, Ledger ledger) {
        this.risco = risco;
        this.bancos = bancos;
        this.ledger = ledger;
    }

    public void transferir(Pedido p) {
        String reserva = risco.reservar(java.util.UUID.randomUUID().toString(), p.bancoOrigem(), p.contaOrigem(), p.centavos());
        String debito = bancos.debitar(java.util.UUID.randomUUID().toString(), p.bancoOrigem(), p.contaOrigem(), p.centavos());
        if (cairDepoisDoDebito) throw new Orquestrador.QuedaDoProcesso();
        try {
            bancos.creditar(java.util.UUID.randomUUID().toString(), p.bancoDestino(), p.contaDestino(), p.centavos());
        } catch (RuntimeException e) {
            bancos.estornar(java.util.UUID.randomUUID().toString(), p.bancoOrigem(), debito);
            risco.liberar(java.util.UUID.randomUUID().toString(), reserva);
            throw e;
        }
        ledger.lancar(java.util.UUID.randomUUID().toString(), p.contaOrigem(), p.contaDestino(), p.centavos());
    }
}
// </regiao ingenua>

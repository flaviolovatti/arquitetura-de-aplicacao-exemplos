// Papel no exemplo: a porta de entrada do caso de uso. MotorDeRisco (depois) e MotorIngenuo
// (antes) a implementam; a API HTTP (adaptadores/Http), a demo e os testes só conhecem esta
// interface, o que permite rodar os dois motores lado a lado na demo.
package exemplos.risco.aplicacao;

import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;

/** A porta de entrada da Risk Engine: quem quer uma decisão (a API HTTP, a demo, os testes) fala com isto. */
public interface AvaliadorDeRisco {
    /** Decide o pedido. Pode bloquear a thread (leitura no conector, espera do single flight). */
    Decisao decidir(PedidoDeDecisao pedido);
}

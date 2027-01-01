package exemplos.risco.aplicacao;

import exemplos.risco.dominio.Decisao;
import exemplos.risco.dominio.Tipos.PedidoDeDecisao;

/** A porta de entrada da Risk Engine: quem quer uma decisão (a API HTTP, a demo, os testes) fala com isto. */
public interface AvaliadorDeRisco {
    Decisao decidir(PedidoDeDecisao pedido);
}

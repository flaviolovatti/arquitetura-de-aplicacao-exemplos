package receptor

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"
)

// ErrDefinitivo marca uma falha que repetir não resolve (pagamento desconhecido, resultado que
// contradiz o anterior). O processador não gasta as outras tentativas: manda direto para a DLQ.
var ErrDefinitivo = errors.New("falha definitiva")

// <regiao destino-api>

// DestinoAPI avisa a API de pagamentos (exemplo 03) de que o banco terminou um pagamento.
// A API move o pagamento para LIQUIDADO ou REJEITADO e encerra a reserva na Risk Engine
// (exemplo 02), o que devolve o valor reservado ao limite do cliente.
//
// Só os status finais interessam à API; os intermediários param aqui, sem erro.
// A resposta decide o que o processador faz:
//
//	2xx       feito (inclusive repetição: a API é idempotente)
//	404, 409  ErrDefinitivo: vai direto para a DLQ, para alguém olhar
//	outro     erro comum: o processador tenta de novo e, se esgotar, manda para a DLQ
//	          (503 é a API dizendo que gravou o status mas não conseguiu encerrar a reserva)
func DestinoAPI(baseURL string, cliente *http.Client) Destino {
	if cliente == nil {
		cliente = &http.Client{Timeout: 2 * time.Second}
	}
	return func(ctx context.Context, ev Evento) error {
		if ev.Status != "LIQUIDADO" && ev.Status != "REJEITADO" {
			return nil
		}
		corpo, _ := json.Marshal(map[string]string{"referencia": ev.Referencia, "status": ev.Status})
		pedido, err := http.NewRequestWithContext(ctx, http.MethodPost, baseURL+"/v1/pagamentos/resultados", bytes.NewReader(corpo))
		if err != nil {
			return err
		}
		pedido.Header.Set("Content-Type", "application/json")
		resposta, err := cliente.Do(pedido)
		if err != nil {
			return err
		}
		defer resposta.Body.Close()
		detalhe, _ := io.ReadAll(io.LimitReader(resposta.Body, 512))
		switch c := resposta.StatusCode; {
		case c >= 200 && c < 300:
			return nil
		case c == http.StatusNotFound || c == http.StatusConflict:
			return fmt.Errorf("%w: API respondeu %d: %s", ErrDefinitivo, c, detalhe)
		default:
			return fmt.Errorf("API respondeu %d: %s", c, detalhe)
		}
	}
}

// </regiao destino-api>

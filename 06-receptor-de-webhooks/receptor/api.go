// api.go liga o receptor ao resto da plataforma: é o efeito de verdade de um evento aplicado.
// O Processador (processador.go) chama o Destino com retry; este arquivo fornece o Destino que
// o serviço usa (cmd/receptor), um cliente HTTP para a API de pagamentos do exemplo 03,
// seguindo o contrato 4.6.1 da ESPECIFICACAO.md (POST /v1/pagamentos/resultados).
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
//
// Quem devolve um erro definitivo o embrulha com fmt.Errorf("%w: ...", ErrDefinitivo, ...);
// o %w guarda o erro original dentro do novo, e errors.Is(err, ErrDefinitivo) o encontra lá.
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
		// Timeout do cliente como rede de segurança; o prazo que vale na prática é o ctx de
		// 2 s que o processador cria para cada tentativa.
		cliente = &http.Client{Timeout: 2 * time.Second}
	}
	// Devolve uma closure: a função interna "lembra" baseURL e cliente, e tem exatamente a
	// assinatura de Destino, então o processador a chama sem saber que é HTTP.
	return func(ctx context.Context, ev Evento) error {
		if ev.Status != "LIQUIDADO" && ev.Status != "REJEITADO" {
			return nil // intermediário: nada a avisar, e nil faz o processador aplicar o status
		}
		// A API encontra o pagamento pela referência (EndToEndId), que ela mesma gerou; o
		// PagamentoID é o id do banco, que ela não conhece. O campo "motivo" do contrato não
		// é enviado: o Evento do banco não o traz.
		corpo, _ := json.Marshal(map[string]string{"referencia": ev.Referencia, "status": ev.Status})
		// WithContext: se o prazo do ctx vencer, a requisição é abortada no meio.
		pedido, err := http.NewRequestWithContext(ctx, http.MethodPost, baseURL+"/v1/pagamentos/resultados", bytes.NewReader(corpo))
		if err != nil {
			return err
		}
		pedido.Header.Set("Content-Type", "application/json")
		resposta, err := cliente.Do(pedido)
		if err != nil {
			return err // API fora do ar, conexão recusada, prazo vencido: transitório, tenta de novo
		}
		defer resposta.Body.Close()
		// Lê no máximo 512 bytes do corpo da resposta, só para pôr no erro (o Problem Details
		// da API diz o "type"); uma resposta gigante não entra inteira na DLQ.
		detalhe, _ := io.ReadAll(io.LimitReader(resposta.Body, 512))
		// switch com inicialização e sem expressão: cada case é uma condição booleana.
		switch c := resposta.StatusCode; {
		case c >= 200 && c < 300:
			return nil
		case c == http.StatusNotFound || c == http.StatusConflict:
			// 404: nenhum pagamento com essa referência. 409: a API já tem o resultado oposto
			// (ex.: LIQUIDADO chegando para um pagamento REJEITADO). Repetir daria a mesma
			// resposta para sempre; precisa de uma pessoa.
			return fmt.Errorf("%w: API respondeu %d: %s", ErrDefinitivo, c, detalhe)
		default:
			// 503 (reserva pendente), 500, 400 e o resto: tentar de novo. O Retry-After do 503
			// é ignorado aqui (é um dos exercícios da página).
			return fmt.Errorf("API respondeu %d: %s", c, detalhe)
		}
	}
}

// </regiao destino-api>

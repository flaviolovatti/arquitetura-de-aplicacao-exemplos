// api_test.go testa o efeito DestinoAPI (api.go) contra uma API de pagamentos de mentira,
// e a regra do processador de não repetir uma falha definitiva (processador.go).
//
// httptest.NewServer sobe um servidor HTTP de verdade numa porta local livre; a URL dele
// (api.URL) faz o papel de http://localhost:8084. Assim o teste exercita o cliente HTTP
// inteiro (montar o pedido, ler o status) sem depender do exemplo 03 estar no ar.
package receptor

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
)

// Garante: status intermediário não chama a API; status final chama uma vez, no caminho
// certo, com a referência e o status no corpo (contrato 4.6.1).
// Como: a API falsa conta os pedidos e guarda o último corpo recebido.
func TestDestinoAPIAvisaSoOsStatusFinais(t *testing.T) {
	var pedidos atomic.Int64 // atômico porque o handler roda em outra goroutine
	var recebido map[string]string
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		pedidos.Add(1)
		if r.Method != http.MethodPost || r.URL.Path != "/v1/pagamentos/resultados" {
			t.Errorf("pedido inesperado: %s %s", r.Method, r.URL.Path)
		}
		_ = json.NewDecoder(r.Body).Decode(&recebido)
		w.WriteHeader(http.StatusOK)
	}))
	defer api.Close()
	destino := DestinoAPI(api.URL, nil)

	if err := destino(context.Background(), Evento{Referencia: "E2E-1", Status: "EM_PROCESSAMENTO"}); err != nil || pedidos.Load() != 0 {
		t.Fatalf("status intermediário não deveria chamar a API (err=%v, pedidos=%d)", err, pedidos.Load())
	}
	if err := destino(context.Background(), Evento{Referencia: "E2E-1", Status: "LIQUIDADO"}); err != nil {
		t.Fatal(err)
	}
	if pedidos.Load() != 1 || recebido["referencia"] != "E2E-1" || recebido["status"] != "LIQUIDADO" {
		t.Fatalf("pedido errado: %d %v", pedidos.Load(), recebido)
	}
}

// Garante: a classificação das respostas. 2xx é sucesso; 404 e 409 são erro definitivo
// (errors.Is(err, ErrDefinitivo)); 503 e 500 são erro comum, que o processador repete.
// Como: uma tabela de casos; a API falsa responde o código guardado em "codigo".
func TestDestinoAPIClassificaAsRespostas(t *testing.T) {
	var codigo atomic.Int64
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(int(codigo.Load()))
	}))
	defer api.Close()
	destino := DestinoAPI(api.URL, nil)
	ev := Evento{Referencia: "E2E-1", Status: "REJEITADO"}

	// Cada caso: o código que a API devolve, se deve haver erro e se o erro é definitivo.
	for _, caso := range []struct {
		codigo           int
		erro, definitivo bool
	}{{200, false, false}, {404, true, true}, {409, true, true}, {503, true, false}, {500, true, false}} {
		codigo.Store(int64(caso.codigo))
		err := destino(context.Background(), ev)
		if (err != nil) != caso.erro || errors.Is(err, ErrDefinitivo) != caso.definitivo {
			t.Errorf("%d: erro=%v", caso.codigo, err)
		}
	}
}

// Garante: com ErrDefinitivo, o processador tenta uma vez só (mesmo podendo tentar 5) e põe
// o evento na DLQ com Tentativas = 1.
// Como: um destino que sempre devolve ErrDefinitivo e conta as chamadas.
func TestFalhaDefinitivaNaoGastaTentativas(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	var chamadas atomic.Int64
	proc := NovoProcessador(10, 1, 5, NovosEstados(), func(context.Context, Evento) error {
		chamadas.Add(1)
		return ErrDefinitivo
	}, log)
	proc.Enfileirar(Evento{IDEvento: "e", PagamentoID: "p", Status: "LIQUIDADO", Versao: 1})
	proc.Esperar()
	if chamadas.Load() != 1 || len(proc.Mortas()) != 1 || proc.Mortas()[0].Tentativas != 1 {
		t.Fatalf("esperava 1 chamada e 1 mensagem morta; chamadas=%d mortas=%v", chamadas.Load(), proc.Mortas())
	}
}

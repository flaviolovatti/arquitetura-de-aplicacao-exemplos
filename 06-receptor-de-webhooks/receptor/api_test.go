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

func TestDestinoAPIAvisaSoOsStatusFinais(t *testing.T) {
	var pedidos atomic.Int64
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

func TestDestinoAPIClassificaAsRespostas(t *testing.T) {
	var codigo atomic.Int64
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(int(codigo.Load()))
	}))
	defer api.Close()
	destino := DestinoAPI(api.URL, nil)
	ev := Evento{Referencia: "E2E-1", Status: "REJEITADO"}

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

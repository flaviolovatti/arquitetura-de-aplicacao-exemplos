package api

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/adaptadores"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/resiliencia"
)

func TestSaldoLidoEPublicadoParaARiskEngine(t *testing.T) {
	sim := httptest.NewServer(simulador.Novo(simulador.Config{}).Handler())
	defer sim.Close()

	recebidos := make(chan SaldoLido, 1)
	risk := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var ev SaldoLido
		_ = json.NewDecoder(r.Body).Decode(&ev)
		recebidos <- ev
		w.WriteHeader(http.StatusAccepted)
	}))
	defer risk.Close()

	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	m := resiliencia.NovasMetricas(nil)
	bancos := map[string]conector.Banco{}
	for _, b := range adaptadores.Todos(sim.URL, http.DefaultClient) {
		bancos[b.Nome()] = resiliencia.Montar(b, 4, resiliencia.Limites{TimeoutPorTentativa: time.Second, ChamadasSimultaneas: 5}, m, log)
	}
	s := &Servidor{Bancos: bancos, Publicador: NovoPublicadorHTTP(risk.URL, 10, log), Metricas: m, PrazoTotal: 3 * time.Second, Log: log}
	api := httptest.NewServer(s.Handler())
	defer api.Close()

	resp, err := http.Get(api.URL + "/v1/contas/aurora/ana-001/saldo")
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("status %v err %v", resp.StatusCode, err)
	}
	if resp.Header.Get("traceparent") == "" {
		t.Error("a resposta deveria devolver o traceparent")
	}
	select {
	case ev := <-recebidos:
		if ev.Conta != "ana-001" || ev.DisponivelCentavos != 150_000 {
			t.Fatalf("evento inesperado: %+v", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a Risk Engine não recebeu o saldo")
	}
}

func TestFalhasViramProblemDetails(t *testing.T) {
	casos := []struct {
		err    error
		status int
		tipo   string
	}{
		{&conector.Falha{Tipo: conector.Ambigua}, 504, "resultado-desconhecido"},
		{&conector.Falha{Tipo: conector.Definitiva}, 422, "recusado-pelo-banco"},
		{conector.ErrCircuitoAberto, 503, "banco-protegido"},
	}
	for _, c := range casos {
		w := httptest.NewRecorder()
		(&Servidor{}).responderFalha(w, c.err)
		if w.Code != c.status || !strings.Contains(w.Body.String(), c.tipo) || w.Header().Get("Content-Type") != "application/problem+json" {
			t.Errorf("%v → %d %s", c.err, w.Code, w.Body.String())
		}
	}
}

package adaptadores

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// Testes de contrato contra o simulador: garantem que cada adaptador entende o formato
// e o jeito de falhar do seu banco.

func subir(t *testing.T, caos map[string]simulador.Caos) (*simulador.Servidor, string) {
	t.Helper()
	sim := simulador.Novo(simulador.Config{Caos: caos})
	srv := httptest.NewServer(sim.Handler())
	t.Cleanup(srv.Close)
	return sim, srv.URL
}

func TestBorealisUsaSaldoDisponivelENaoOContabil(t *testing.T) {
	_, url := subir(t, nil)
	s, err := NovoBorealis(url, http.DefaultClient).LerSaldo(context.Background(), "ana-101")
	if err != nil || s.DisponivelCentavos != 50_000 {
		t.Fatalf("saldo = %+v, err = %v", s, err)
	}
}

func TestCerradoTraduzCodigosDoCorpo(t *testing.T) {
	_, url := subir(t, nil)
	c := NovoCerrado(url, http.DefaultClient)
	s, err := c.LerSaldo(context.Background(), "eva-202")
	if err != nil || s.DisponivelCentavos != 75_000 {
		t.Fatalf("saldo = %+v, err = %v", s, err)
	}
	_, err = c.LerSaldo(context.Background(), "nao-existe")
	if conector.Tipo(err) != conector.Definitiva {
		t.Fatalf("conta inexistente com HTTP 200 deveria virar falha definitiva, veio %v", err)
	}
}

func TestCerradoIndisponivelETransitorio(t *testing.T) {
	_, url := subir(t, map[string]simulador.Caos{simulador.Cerrado: {TaxaErro: 1}})
	_, err := NovoCerrado(url, http.DefaultClient).LerSaldo(context.Background(), "eva-202")
	if conector.Tipo(err) != conector.Transitoria {
		t.Fatalf("código 99 deveria ser transitório, veio %v", err)
	}
}

func TestCerradoNSUDuplicadoContaComoSucesso(t *testing.T) {
	sim, url := subir(t, nil)
	c := NovoCerrado(url, http.DefaultClient)
	p := conector.PedidoDePagamento{Banco: "cerrado", Conta: "eva-202", Centavos: 990, Destino: "loja", Referencia: "E2E-NSU-1"}
	for range 2 {
		if _, err := c.Pagar(context.Background(), p); err != nil {
			t.Fatal(err)
		}
	}
	if n := len(sim.Pagamentos()); n != 1 {
		t.Fatalf("esperava 1 pagamento, veio %d", n)
	}
}

func TestPostSemRespostaEAmbiguo(t *testing.T) {
	_, url := subir(t, map[string]simulador.Caos{simulador.Borealis: {TaxaRespostaPerdida: 1}})
	ctx, cancelar := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancelar()
	_, err := NovoBorealis(url, http.DefaultClient).Pagar(ctx, conector.PedidoDePagamento{Conta: "ana-101", Centavos: 100, Referencia: "E2E-X"})
	if conector.Tipo(err) != conector.Ambigua {
		t.Fatalf("esperava ambígua, veio %v", err)
	}
}

func TestLimiteDaAuroraTrazRetryAfter(t *testing.T) {
	_, url := subir(t, map[string]simulador.Caos{simulador.Aurora: {LimitePorSegundo: 1}})
	a := NovoAurora(url, http.DefaultClient)
	_, _ = a.LerSaldo(context.Background(), "ana-001")
	_, err := a.LerSaldo(context.Background(), "ana-001")
	f, ok := err.(*conector.Falha)
	if !ok || f.RetryAfter != time.Second {
		b, _ := json.Marshal(f)
		t.Fatalf("esperava falha com Retry-After de 1s, veio %v %s", err, b)
	}
}

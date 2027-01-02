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

// subir inicia o simulador (00-bancos-simulados) num servidor HTTP de teste, com o caos
// pedido, e devolve o simulador (para inspecionar os pagamentos) e a URL. t.Cleanup desliga
// o servidor quando o teste acaba; t.Helper faz os erros apontarem para a linha do teste.
func subir(t *testing.T, caos map[string]simulador.Caos) (*simulador.Servidor, string) {
	t.Helper()
	sim := simulador.Novo(simulador.Config{Caos: caos})
	srv := httptest.NewServer(sim.Handler())
	t.Cleanup(srv.Close)
	return sim, srv.URL
}

// Garantia: do Borealis, o adaptador usa o saldo "available", e não o primeiro da lista
// ("booked"). Como prova: a conta ana-101 tem disponível R$ 500,00 no simulador.
func TestBorealisUsaSaldoDisponivelENaoOContabil(t *testing.T) {
	_, url := subir(t, nil)
	s, err := NovoBorealis(url, http.DefaultClient).LerSaldo(context.Background(), "ana-101")
	if err != nil || s.DisponivelCentavos != 50_000 {
		t.Fatalf("saldo = %+v, err = %v", s, err)
	}
}

// Garantia: o adaptador do Cerrado lê o código do corpo, e não o HTTP 200. Como prova: a
// vírgula decimal vira centavos certos, e conta inexistente (HTTP 200, código de erro) vira
// falha definitiva em vez de sucesso.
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

// Garantia: "sistema indisponível" (código 99) é transitório, portanto repetível. Como prova:
// com 100% de erro no simulador, a falha sai com Tipo Transitoria.
func TestCerradoIndisponivelETransitorio(t *testing.T) {
	_, url := subir(t, map[string]simulador.Caos{simulador.Cerrado: {TaxaErro: 1}})
	_, err := NovoCerrado(url, http.DefaultClient).LerSaldo(context.Background(), "eva-202")
	if conector.Tipo(err) != conector.Transitoria {
		t.Fatalf("código 99 deveria ser transitório, veio %v", err)
	}
}

// Garantia: repetir um pagamento aprovado no Cerrado com o mesmo NSU não paga duas vezes e
// não é erro. Como prova: dois Pagar com a mesma referência, os dois sem erro (o 94 da
// repetição é resolvido pela consulta, que diz "aprovado"), e um único pagamento no simulador.
func TestCerradoNSUDuplicadoDeOriginalAprovadoESucesso(t *testing.T) {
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

// Garantia: um POST que saiu e não teve resposta é classificado como ambíguo. Como prova: o
// simulador executa e nunca responde; o prazo de 200 ms acaba e a falha sai como Ambigua.
func TestPostSemRespostaEAmbiguo(t *testing.T) {
	_, url := subir(t, map[string]simulador.Caos{simulador.Borealis: {TaxaRespostaPerdida: 1}})
	ctx, cancelar := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancelar()
	_, err := NovoBorealis(url, http.DefaultClient).Pagar(ctx, conector.PedidoDePagamento{Conta: "ana-101", Centavos: 100, Referencia: "E2E-X"})
	if conector.Tipo(err) != conector.Ambigua {
		t.Fatalf("esperava ambígua, veio %v", err)
	}
}

// Garantia: um 429 traz o Retry-After do banco para dentro da Falha. Como prova: com limite
// de 1/s, a segunda leitura seguida toma 429 e a Falha vem com RetryAfter de 1 s.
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

// Garantia: o 94 ("NSU já recebido") não vira sucesso quando o pagamento original foi
// recusado. Como prova: o primeiro pedido pede mais do que o saldo de ana-201 (R$ 200,00) e
// é recusado; a repetição com o mesmo NSU recebe 94 e, mesmo assim, não pode sair sem erro.
func TestCerradoNSUDuplicadoDeOriginalRecusadoNaoESucesso(t *testing.T) {
	_, url := subir(t, nil)
	c := NovoCerrado(url, http.DefaultClient)
	p := conector.PedidoDePagamento{Banco: "cerrado", Conta: "ana-201", Centavos: 50_000, Destino: "loja", Referencia: "E2E-NSU-RECUSADO"}
	if _, err := c.Pagar(context.Background(), p); conector.Tipo(err) != conector.Definitiva {
		t.Fatalf("o primeiro pedido deveria ser recusado por saldo, veio %v", err)
	}
	r, err := c.Pagar(context.Background(), p)
	if err == nil {
		t.Fatalf("a repetição (94) de um pagamento recusado saiu como sucesso: %+v", r)
	}
	if conector.Tipo(err) != conector.Definitiva {
		t.Fatalf("a repetição deveria trazer a recusa original (definitiva), veio %v", err)
	}
}

// Garantia: se a consulta do NSU não disser o desfecho, o 94 fica ambíguo (resultado
// desconhecido), e não vira sucesso. Como prova: um Cerrado falso que responde 94 à
// transferência e 99 (indisponível) à consulta; a falha sai com Tipo Ambigua.
func TestCerradoNSUDuplicadoSemConsultaEAmbiguo(t *testing.T) {
	falso := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/cerrado/transferencia" {
			_, _ = w.Write([]byte(`{"codigo":"94","mensagem":"NSU DUPLICADO","protocolo":"cer-00001"}`))
			return
		}
		_, _ = w.Write([]byte(`{"codigo":"99","mensagem":"SISTEMA INDISPONIVEL"}`))
	}))
	t.Cleanup(falso.Close)
	p := conector.PedidoDePagamento{Conta: "eva-202", Centavos: 100, Destino: "loja", Referencia: "E2E-NSU-2"}
	_, err := NovoCerrado(falso.URL, http.DefaultClient).Pagar(context.Background(), p)
	if conector.Tipo(err) != conector.Ambigua {
		t.Fatalf("94 sem desfecho conhecido deveria ser ambíguo, veio %v", err)
	}
}

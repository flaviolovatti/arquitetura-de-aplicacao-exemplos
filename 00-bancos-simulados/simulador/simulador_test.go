package simulador

import (
	"bytes"
	"encoding/json"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestLerDecimalNaoPassaPorFloat(t *testing.T) {
	casos := map[string]int64{"0.10": 10, "1234.5": 123450, "7": 700, "-3.01": -301}
	for texto, esperado := range casos {
		got, err := LerDecimal(texto, '.')
		if err != nil || got != esperado {
			t.Errorf("LerDecimal(%q) = %d, %v; esperado %d", texto, got, err, esperado)
		}
	}
	if _, err := LerDecimal("1.234", '.'); err == nil {
		t.Error("três casas decimais deveriam ser recusadas")
	}
	if got, _ := LerDecimal("1234,56", ','); got != 123456 {
		t.Errorf("vírgula decimal: %d", got)
	}
}

func TestAuroraRespeitaIdempotencyKey(t *testing.T) {
	s := Novo(Config{})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()

	corpo := `{"conta_origem":"ana-001","valor_centavos":1000,"destino":"loja","referencia":"E2E-1"}`
	for range 3 {
		req, _ := http.NewRequest("POST", srv.URL+"/aurora/v1/pagamentos", strings.NewReader(corpo))
		req.Header.Set("Idempotency-Key", "chave-1")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	if n := len(s.Pagamentos()); n != 1 {
		t.Fatalf("esperava 1 pagamento com a mesma chave, veio %d", n)
	}
	if saldo, _ := s.Saldo(Aurora, "ana-001"); saldo != 149_000 {
		t.Fatalf("saldo debitado mais de uma vez: %d", saldo)
	}
}

func TestBorealisDuplicaSemIdempotencia(t *testing.T) {
	s := Novo(Config{})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	corpo := []byte(`{"debtorAccount":"ana-101","amount":"10.00","creditor":"loja","endToEndId":"E2E-2"}`)
	for range 2 {
		resp, err := http.Post(srv.URL+"/borealis/api/payments", "application/json", bytes.NewReader(corpo))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	if n := len(s.Pagamentos()); n != 2 {
		t.Fatalf("o Borealis deveria criar 2 pagamentos (é o defeito que ele simula), criou %d", n)
	}
}

func TestCerradoDevolveErroComHTTP200(t *testing.T) {
	s := Novo(Config{})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	resp, err := http.Get(srv.URL + "/cerrado/saldo?conta=nao-existe")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var corpo map[string]string
	_ = json.NewDecoder(resp.Body).Decode(&corpo)
	if resp.StatusCode != 200 || corpo["codigo"] != "51" {
		t.Fatalf("status=%d corpo=%v", resp.StatusCode, corpo)
	}
}

func TestCaosLimiteDeRequisicoes(t *testing.T) {
	s := Novo(Config{Caos: map[string]Caos{Aurora: {LimitePorSegundo: 2}}})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	codigos := map[int]int{}
	for range 5 {
		resp, err := http.Get(srv.URL + "/aurora/v1/contas/ana-001/saldo")
		if err != nil {
			t.Fatal(err)
		}
		codigos[resp.StatusCode]++
		resp.Body.Close()
	}
	if codigos[429] < 3 {
		t.Fatalf("esperava pelo menos 3 respostas 429, veio %v", codigos)
	}
}

func TestAssinaturaMudaSeOCorpoMudar(t *testing.T) {
	agora := time.Unix(1_700_000_000, 0)
	a := Assinar("s", agora, []byte(`{"status":"LIQUIDADO"}`))
	b := Assinar("s", agora, []byte(`{"status":"REJEITADO"}`))
	if a == b || !strings.HasPrefix(a, "t=1700000000,v1=") {
		t.Fatalf("assinaturas: %s / %s", a, b)
	}
}

func TestGerarEnviosComCaosDuplicaEDesordena(t *testing.T) {
	p := Pagamento{ID: "aur-1", Banco: Aurora, Status: StatusLiquidado}
	envios := GerarEnvios(p, "s", CaosWebhook{TaxaDuplicado: 1, TaxaForaDeOrdem: 1}, rand.New(rand.NewPCG(1, 2)), time.Now())
	if len(envios) != 4 {
		t.Fatalf("esperava 4 envios (2 eventos duplicados), veio %d", len(envios))
	}
	var primeiro Evento
	_ = json.Unmarshal(envios[0].Corpo, &primeiro)
	if primeiro.Versao != 3 {
		t.Fatalf("o primeiro evento deveria ser o mais novo (fora de ordem), veio versão %d", primeiro.Versao)
	}
}

func TestExtratoTemTarifaSemEndToEndId(t *testing.T) {
	dia := time.Date(2027, 1, 4, 10, 0, 0, 0, time.UTC)
	xml := string(GerarCamt053(Aurora, "ana-001", dia, []Pagamento{
		{ID: "aur-1", Conta: "ana-001", Centavos: 1990, Referencia: "E2E-9", Status: StatusLiquidado, CriadoEm: dia},
	}, 1290))
	if !strings.Contains(xml, "<EndToEndId>E2E-9</EndToEndId>") || !strings.Contains(xml, "TARIFA") {
		t.Fatal(xml)
	}
}

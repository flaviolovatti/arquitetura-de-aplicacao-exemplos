// Testes do simulador. Eles não testam "o banco funciona", e sim que cada DEFEITO simulado
// acontece de verdade: se o Borealis parasse de duplicar, os testes do conector (01) que
// dependem disso passariam sem provar nada. Os testes HTTP usam httptest.NewServer, que sobe
// o Handler numa porta local aleatória, sem caos (Config{}), salvo quando o teste liga um.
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

// Garante que a conversão de texto para centavos é exata: casas faltando são completadas
// ("1234.5" = 123450, não 12345), o sinal vale para a parte decimal ("-3.01" = -301),
// três casas são recusadas e a vírgula funciona como separador do Cerrado.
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

// Garante a idempotência da Aurora: três POSTs com a mesma Idempotency-Key criam um só
// pagamento e debitam R$ 10,00 uma vez só (R$ 1.500,00 vira R$ 1.490,00).
func TestAuroraRespeitaIdempotencyKey(t *testing.T) {
	s := Novo(Config{})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()

	corpo := `{"conta_origem":"ana-001","valor_centavos":1000,"destino":"loja","referencia":"E2E-1"}`
	for range 3 { // for range N (Go 1.22+): repete N vezes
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

// Garante o defeito do Borealis: o mesmo corpo, inclusive o mesmo endToEndId, enviado duas
// vezes vira dois pagamentos. É o que obriga o conector a consultar antes de repetir.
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

// Garante a mania do Cerrado: conta inexistente responde HTTP 200 com o código 51 no corpo.
// Um cliente que só olha o status trataria isso como sucesso.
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

// Garante a consulta por NSU do Cerrado: ela devolve a resposta que o pedido original teve,
// que o 94 da repetição esconde. Como prova: um pagamento recusado por saldo consulta com
// codigo_original 51, e um NSU que nunca chegou volta com o código 25.
func TestCerradoConsultaPorNSUDizODesfechoOriginal(t *testing.T) {
	s := Novo(Config{})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	corpo := `{"conta":"ana-201","valor":"500,00","favorecido":"loja","nsu":"N-1"}`
	resp, err := http.Post(srv.URL+"/cerrado/transferencia", "application/json", strings.NewReader(corpo))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	consultar := func(nsu string) map[string]string {
		resp, err := http.Get(srv.URL + "/cerrado/consulta?nsu=" + nsu)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var c map[string]string
		_ = json.NewDecoder(resp.Body).Decode(&c)
		return c
	}
	if c := consultar("N-1"); c["codigo"] != "00" || c["codigo_original"] != "51" || c["protocolo"] == "" {
		t.Fatalf("consulta do recusado = %v", c)
	}
	if c := consultar("N-nunca"); c["codigo"] != "25" {
		t.Fatalf("consulta de NSU desconhecido = %v", c)
	}
}

// Garante o balde de fichas: com limite 2 por segundo, 5 requisições seguidas (bem menos
// de um segundo) passam 2 e recebem 429 nas outras 3. "Pelo menos 3" tolera uma ficha
// recarregada se a máquina estiver lenta.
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

// Garante que a assinatura depende do corpo (trocar LIQUIDADO por REJEITADO muda o HMAC)
// e que o formato começa com o timestamp em segundos, como o receptor (06) espera.
func TestAssinaturaMudaSeOCorpoMudar(t *testing.T) {
	agora := time.Unix(1_700_000_000, 0)
	a := Assinar("s", agora, []byte(`{"status":"LIQUIDADO"}`))
	b := Assinar("s", agora, []byte(`{"status":"REJEITADO"}`))
	if a == b || !strings.HasPrefix(a, "t=1700000000,v1=") {
		t.Fatalf("assinaturas: %s / %s", a, b)
	}
}

// Garante o caos da entrega com taxas 1 (sempre acontece, sem depender da sorte): cada um
// dos 2 eventos sai duplicado (4 envios) e o primeiro a sair é a versão 3, a mais nova.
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

// Garante o que a reconciliação (07) precisa do extrato: o pagamento liquidado aparece
// com o seu EndToEndId e a tarifa não solicitada também aparece. Chama GerarCamt053
// direto, sem HTTP, com um pagamento montado à mão.
func TestExtratoTemTarifaSemEndToEndId(t *testing.T) {
	dia := time.Date(2027, 1, 4, 10, 0, 0, 0, time.UTC)
	xml := string(GerarCamt053(Aurora, "ana-001", dia, []Pagamento{
		{ID: "aur-1", Conta: "ana-001", Centavos: 1990, Referencia: "E2E-9", Status: StatusLiquidado, CriadoEm: dia},
	}, 1290))
	if !strings.Contains(xml, "<EndToEndId>E2E-9</EndToEndId>") || !strings.Contains(xml, "TARIFA") {
		t.Fatal(xml)
	}
}

package simulador

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// ---------------------------------------------------------------- Aurora (moderna)

type auroraSaldo struct {
	Conta         string    `json:"conta"`
	SaldoCentavos int64     `json:"saldo_centavos"`
	Moeda         string    `json:"moeda"`
	AtualizadoEm  time.Time `json:"atualizado_em"`
}

type auroraPedido struct {
	ContaOrigem   string `json:"conta_origem"`
	ValorCentavos int64  `json:"valor_centavos"`
	Destino       string `json:"destino"`
	Referencia    string `json:"referencia"`
}

func (s *Servidor) auroraSaldo(w http.ResponseWriter, r *http.Request) {
	conta := r.PathValue("conta")
	saldo, ok := s.Saldo(Aurora, conta)
	if !ok {
		escreverJSON(w, http.StatusNotFound, map[string]string{"erro": "conta não encontrada"})
		return
	}
	escreverJSON(w, http.StatusOK, auroraSaldo{Conta: conta, SaldoCentavos: saldo, Moeda: "BRL", AtualizadoEm: time.Now().UTC()})
}

func (s *Servidor) auroraPagamento(w http.ResponseWriter, r *http.Request) {
	var p auroraPedido
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil || p.ValorCentavos <= 0 {
		escreverJSON(w, http.StatusBadRequest, map[string]string{"erro": "pedido inválido"})
		return
	}
	// A Aurora respeita Idempotency-Key: repetir o mesmo POST devolve o mesmo pagamento.
	chave := r.Header.Get("Idempotency-Key")
	pg, c, repetido, saldoOk := s.registrar(Aurora, chave, p.ContaOrigem, p.ValorCentavos, p.Destino, p.Referencia)
	if repetido {
		escreverJSON(w, http.StatusOK, map[string]string{"id": c.ID, "status": c.Status})
		return
	}
	if !saldoOk {
		go s.avancar(pg, StatusRejeitado)
		escreverJSON(w, http.StatusUnprocessableEntity, map[string]string{"id": c.ID, "erro": "saldo insuficiente"})
		return
	}
	go s.avancar(pg, StatusLiquidado)
	escreverJSON(w, http.StatusCreated, map[string]string{"id": c.ID, "status": c.Status})
}

// ---------------------------------------------------------------- Borealis (assíncrona, sem idempotência)

type borealisSaldo struct {
	AccountID string `json:"accountId"`
	Balances  []struct {
		Type     string `json:"type"`
		Amount   string `json:"amount"`
		Currency string `json:"currency"`
	} `json:"balances"`
	AsOf string `json:"asOf"`
}

type borealisPedido struct {
	DebtorAccount string `json:"debtorAccount"`
	Amount        string `json:"amount"`
	Creditor      string `json:"creditor"`
	EndToEndID    string `json:"endToEndId"`
}

func (s *Servidor) borealisSaldo(w http.ResponseWriter, r *http.Request) {
	conta := r.PathValue("conta")
	saldo, ok := s.Saldo(Borealis, conta)
	if !ok {
		escreverJSON(w, http.StatusNotFound, map[string]string{"error": "account not found"})
		return
	}
	var resp borealisSaldo
	resp.AccountID = conta
	resp.AsOf = time.Now().UTC().Format(time.RFC3339)
	// Dois saldos: "booked" (contábil) e "available" (disponível). A Risk Engine precisa do
	// disponível; confundir os dois é um erro clássico de integração.
	for _, t := range []struct {
		tipo  string
		valor int64
	}{{"booked", saldo + 2_500}, {"available", saldo}} {
		resp.Balances = append(resp.Balances, struct {
			Type     string `json:"type"`
			Amount   string `json:"amount"`
			Currency string `json:"currency"`
		}{t.tipo, FormatarPonto(t.valor), "BRL"})
	}
	escreverJSON(w, http.StatusOK, resp)
}

func (s *Servidor) borealisPagamento(w http.ResponseWriter, r *http.Request) {
	var p borealisPedido
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil {
		escreverJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid body"})
		return
	}
	centavos, err := LerDecimal(p.Amount, '.')
	if err != nil || centavos <= 0 {
		escreverJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid amount"})
		return
	}
	// Sem chave de deduplicação: cada POST vira um pagamento novo. Um cliente que faz
	// retry cego aqui paga duas vezes.
	pg, c, _, saldoOk := s.registrar(Borealis, "", p.DebtorAccount, centavos, p.Creditor, p.EndToEndID)
	// O Borealis aceita primeiro e rejeita depois, só pelo webhook: o 202 não garante nada.
	final := StatusLiquidado
	if !saldoOk {
		final = StatusRejeitado
	}
	go s.avancar(pg, final)
	escreverJSON(w, http.StatusAccepted, map[string]string{"paymentId": c.ID, "state": "PENDING"})
}

// borealisConsulta atende GET /borealis/api/payments?endToEndId=...
// Como o Borealis não tem idempotência, é consultando pela referência que o cliente descobre
// se um POST que deu timeout chegou ou não a ser executado.
func (s *Servidor) borealisConsulta(w http.ResponseWriter, r *http.Request) {
	e2e := r.URL.Query().Get("endToEndId")
	out := []map[string]string{}
	for _, p := range s.Pagamentos() {
		if p.Banco == Borealis && p.Referencia == e2e {
			out = append(out, map[string]string{"paymentId": p.ID, "state": p.Status})
		}
	}
	escreverJSON(w, http.StatusOK, out)
}

// ---------------------------------------------------------------- Cerrado (legada)

type cerradoPedido struct {
	Conta      string `json:"conta"`
	Valor      string `json:"valor"` // "1234,56"
	Favorecido string `json:"favorecido"`
	NSU        string `json:"nsu"`
}

func (s *Servidor) cerradoSaldo(w http.ResponseWriter, r *http.Request) {
	conta := r.URL.Query().Get("conta")
	saldo, ok := s.Saldo(Cerrado, conta)
	if !ok {
		// Repare: HTTP 200 mesmo com erro. Quem só olha o status acha que deu certo.
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "51", "mensagem": "CONTA INEXISTENTE"})
		return
	}
	escreverJSON(w, http.StatusOK, map[string]string{"codigo": "00", "mensagem": "OK", "saldo": FormatarVirgula(saldo)})
}

func (s *Servidor) cerradoPagamento(w http.ResponseWriter, r *http.Request) {
	var p cerradoPedido
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil {
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "30", "mensagem": "FORMATO INVALIDO"})
		return
	}
	centavos, err := LerDecimal(p.Valor, ',')
	if err != nil || centavos <= 0 || p.NSU == "" {
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "30", "mensagem": "FORMATO INVALIDO"})
		return
	}
	pg, c, repetido, saldoOk := s.registrar(Cerrado, p.NSU, p.Conta, centavos, p.Favorecido, p.NSU)
	if repetido {
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "94", "mensagem": "NSU DUPLICADO", "protocolo": c.ID})
		return
	}
	if !saldoOk {
		go s.avancar(pg, StatusRejeitado)
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "51", "mensagem": "SALDO INSUFICIENTE", "protocolo": c.ID})
		return
	}
	go s.avancar(pg, StatusLiquidado)
	escreverJSON(w, http.StatusOK, map[string]string{"codigo": "00", "mensagem": "OK", "protocolo": c.ID})
}

// ---------------------------------------------------------------- dinheiro em texto

// FormatarPonto escreve centavos como "1234.56".
func FormatarPonto(c int64) string { return formatar(c, ".") }

// FormatarVirgula escreve centavos como "1234,56".
func FormatarVirgula(c int64) string { return formatar(c, ",") }

func formatar(c int64, sep string) string {
	sinal := ""
	if c < 0 {
		sinal, c = "-", -c
	}
	return fmt.Sprintf("%s%d%s%02d", sinal, c/100, sep, c%100)
}

// LerDecimal converte "1234.56" ou "1234,56" em centavos sem passar por float.
// Dinheiro em float64 perde centavos (0.1 + 0.2 != 0.3); por isso todo o repositório
// trabalha com inteiros em centavos e só converte na borda.
func LerDecimal(texto string, sep byte) (int64, error) {
	texto = strings.TrimSpace(texto)
	inteiro, frac, _ := strings.Cut(texto, string(sep))
	if len(frac) > 2 {
		return 0, fmt.Errorf("mais de duas casas decimais: %q", texto)
	}
	for len(frac) < 2 {
		frac += "0"
	}
	negativo := strings.HasPrefix(inteiro, "-")
	inteiro = strings.TrimPrefix(inteiro, "-")
	i, err := strconv.ParseInt(inteiro, 10, 64)
	if err != nil {
		return 0, err
	}
	f, err := strconv.ParseInt(frac, 10, 64)
	if err != nil {
		return 0, err
	}
	v := i*100 + f
	if negativo {
		v = -v
	}
	return v, nil
}

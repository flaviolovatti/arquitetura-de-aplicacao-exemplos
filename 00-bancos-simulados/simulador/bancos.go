// Os handlers HTTP de cada banco. Os três fazem a mesma coisa (ler saldo, pedir pagamento)
// com formatos deliberadamente diferentes: nomes de campo, representação do dinheiro,
// códigos de erro e garantias de repetição. Todos chamam as mesmas funções de servidor.go
// (Saldo, registrar, avancar), então a diferença entre os bancos é só "de fachada", que é
// exatamente o que o adaptador de cada banco no conector (01) precisa traduzir.
//
// No fim do arquivo ficam as funções de dinheiro em texto (FormatarPonto, LerDecimal),
// usadas também pelo extrato e pelo conector.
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

// auroraSaldo é a resposta de GET /aurora/v1/contas/{conta}/saldo. As tags `json:"..."`
// dizem o nome do campo no JSON; sem elas o Go usaria o nome da struct (SaldoCentavos).
type auroraSaldo struct {
	Conta         string    `json:"conta"`
	SaldoCentavos int64     `json:"saldo_centavos"`
	Moeda         string    `json:"moeda"`
	AtualizadoEm  time.Time `json:"atualizado_em"`
}

// auroraPedido é o corpo de POST /aurora/v1/pagamentos. Dinheiro como inteiro em centavos:
// o formato mais seguro, sem vírgula, ponto nem arredondamento.
type auroraPedido struct {
	ContaOrigem   string `json:"conta_origem"`
	ValorCentavos int64  `json:"valor_centavos"`
	Destino       string `json:"destino"`
	Referencia    string `json:"referencia"`
}

// auroraSaldo lê o saldo. Erros com o status HTTP certo (404), como manda o REST.
func (s *Servidor) auroraSaldo(w http.ResponseWriter, r *http.Request) {
	conta := r.PathValue("conta") // PathValue lê o curinga {conta} da rota (Go 1.22+)
	saldo, ok := s.Saldo(Aurora, conta)
	if !ok {
		escreverJSON(w, http.StatusNotFound, map[string]string{"erro": "conta não encontrada"})
		return
	}
	escreverJSON(w, http.StatusOK, auroraSaldo{Conta: conta, SaldoCentavos: saldo, Moeda: "BRL", AtualizadoEm: time.Now().UTC()})
}

// auroraPagamento cria um pagamento de forma síncrona: responde 201 com o status já
// conhecido, 422 se não há saldo, 200 com o mesmo pagamento se a Idempotency-Key repetir.
func (s *Servidor) auroraPagamento(w http.ResponseWriter, r *http.Request) {
	var p auroraPedido
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil || p.ValorCentavos <= 0 {
		escreverJSON(w, http.StatusBadRequest, map[string]string{"erro": "pedido inválido"})
		return
	}
	// A Aurora respeita Idempotency-Key: repetir o mesmo POST devolve o mesmo pagamento.
	// Sem o cabeçalho, a chave fica vazia e a Aurora se comporta como o Borealis (duplica).
	// Simplificação: ela não compara o corpo; uma API real (como a do exemplo 03) recusa a
	// mesma chave com outro corpo.
	chave := r.Header.Get("Idempotency-Key")
	pg, c, repetido, saldoOk := s.registrar(Aurora, chave, p.ContaOrigem, p.ValorCentavos, p.Destino, p.Referencia)
	if repetido {
		// 200 (e não 201): nada foi criado agora. Nenhum webhook novo é disparado.
		escreverJSON(w, http.StatusOK, map[string]string{"id": c.ID, "status": c.Status})
		return
	}
	if !saldoOk {
		// Recusa síncrona, mas o pagamento existe e também recebe o webhook REJEITADO.
		go s.avancar(pg, StatusRejeitado)
		escreverJSON(w, http.StatusUnprocessableEntity, map[string]string{"id": c.ID, "erro": "saldo insuficiente"})
		return
	}
	go s.avancar(pg, StatusLiquidado)
	// c é a cópia tirada sob a trava em registrar: ler pg.Status aqui seria uma corrida de
	// dados com a goroutine de avancar, que o go test -race acusaria.
	escreverJSON(w, http.StatusCreated, map[string]string{"id": c.ID, "status": c.Status})
}

// ---------------------------------------------------------------- Borealis (assíncrona, sem idempotência)

// borealisSaldo imita o formato dos padrões de Open Banking: nomes em inglês, uma lista de
// saldos com tipo, valor como texto decimal e a data de referência (asOf).
type borealisSaldo struct {
	AccountID string `json:"accountId"`
	Balances  []struct {
		Type     string `json:"type"`
		Amount   string `json:"amount"`
		Currency string `json:"currency"`
	} `json:"balances"`
	AsOf string `json:"asOf"`
}

// borealisPedido é o corpo de POST /borealis/api/payments. O endToEndId é a referência
// do pagamento escolhida pelo cliente: é por ela que dá para consultar depois.
type borealisPedido struct {
	DebtorAccount string `json:"debtorAccount"`
	Amount        string `json:"amount"`
	Creditor      string `json:"creditor"`
	EndToEndID    string `json:"endToEndId"`
}

// borealisSaldo lê o saldo e devolve os dois tipos de saldo.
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
	// disponível; confundir os dois é um erro clássico de integração. Aqui o contábil é
	// sempre R$ 25,00 maior, como se houvesse um valor bloqueado, para a confusão aparecer.
	// O laço percorre uma lista de structs anônimas (tipo declarado ali mesmo, sem nome).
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

// borealisPagamento aceita o pedido com 202 (Accepted: "recebi, ainda não processei")
// e só conta o resultado pelo webhook.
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
	// Converte texto em centavos sem float. "10.00" vira 1000; "10.001" é recusado.
	// Sem chave de deduplicação: cada POST vira um pagamento novo. Um cliente que faz
	// retry cego aqui paga duas vezes.
	// O "" na chave é o que desliga a deduplicação em registrar.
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
	// Começa como lista vazia (e não nil) para o JSON sair [] e não null quando não há
	// nada: "não achei" precisa ser uma resposta clara. Mais de um item = foi duplicado.
	out := []map[string]string{}
	for _, p := range s.Pagamentos() {
		if p.Banco == Borealis && p.Referencia == e2e {
			out = append(out, map[string]string{"paymentId": p.ID, "state": p.Status})
		}
	}
	escreverJSON(w, http.StatusOK, out)
}

// ---------------------------------------------------------------- Cerrado (legada)

// cerradoPedido é o corpo de POST /cerrado/transferencia. NSU ("número sequencial único")
// é o identificador que o cliente gera para cada transação, herança dos sistemas de
// cartão e TEF; o Cerrado o usa para deduplicar.
type cerradoPedido struct {
	Conta      string `json:"conta"`
	Valor      string `json:"valor"` // "1234,56"
	Favorecido string `json:"favorecido"`
	NSU        string `json:"nsu"`
}

// cerradoSaldo lê o saldo pela query string (?conta=), sem data de referência.
// Códigos usados pelo Cerrado, sempre com HTTP 200: 00 OK, 25 NSU não encontrado (na
// consulta), 30 formato inválido, 51 conta inexistente ou saldo insuficiente, 94 NSU
// duplicado, 97 excesso de requisições, 99 sistema indisponível (os dois últimos vêm do
// caos, em servidor.go).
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

// cerradoPagamento faz uma transferência síncrona e devolve um "protocolo" (o id interno).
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
	// O NSU entra duas vezes: como chave de deduplicação e como referência (EndToEndId).
	pg, c, repetido, saldoOk := s.registrar(Cerrado, p.NSU, p.Conta, centavos, p.Favorecido, p.NSU)
	if repetido {
		// Atenção: o 94 diz que o NSU já foi recebido e devolve o protocolo, mas não diz se
		// o pagamento original foi aprovado ou recusado. Quem repete descobre que "chegou",
		// não que "pagou"; para saber o desfecho, consulta (GET /cerrado/consulta).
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

// cerradoConsulta atende GET /cerrado/consulta?nsu=: devolve o protocolo e a resposta que o
// pedido original recebeu (00 aprovado, 51 saldo insuficiente). É o complemento do 94: o 94
// diz que o NSU "chegou"; a consulta diz o que aconteceu com ele. Bancos legados costumam
// oferecer essa "consulta de transação por NSU" justamente para quem perdeu a resposta.
// NSU que o banco nunca viu volta com o código 25 (registro não encontrado), sempre HTTP 200.
func (s *Servidor) cerradoConsulta(w http.ResponseWriter, r *http.Request) {
	nsu := r.URL.Query().Get("nsu")
	s.mu.Lock()
	p, ok := s.porChave[Cerrado+"|"+nsu]
	var c Pagamento
	if ok {
		c = *p
	}
	s.mu.Unlock()
	if !ok || nsu == "" {
		escreverJSON(w, http.StatusOK, map[string]string{"codigo": "25", "mensagem": "NSU NAO ENCONTRADO"})
		return
	}
	original, mensagem := "00", "OK"
	if c.semSaldo {
		original, mensagem = "51", "SALDO INSUFICIENTE"
	}
	escreverJSON(w, http.StatusOK, map[string]string{"codigo": "00", "mensagem": "OK", "protocolo": c.ID,
		"codigo_original": original, "mensagem_original": mensagem})
}

// ---------------------------------------------------------------- dinheiro em texto

// FormatarPonto escreve centavos como "1234.56".
func FormatarPonto(c int64) string { return formatar(c, ".") }

// FormatarVirgula escreve centavos como "1234,56".
func FormatarVirgula(c int64) string { return formatar(c, ",") }

// formatar faz o trabalho das duas acima: parte inteira, separador e dois dígitos de
// centavos (%02d completa com zero: 5 centavos vira "05"). O sinal é tratado à parte
// porque -105 / 100 = -1 e -105 % 100 = -5 em Go, o que daria "-1.-5".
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
	// Cut separa no primeiro separador: "1234.5" vira "1234" e "5". Sem separador, frac = "".
	inteiro, frac, _ := strings.Cut(texto, string(sep))
	if len(frac) > 2 {
		return 0, fmt.Errorf("mais de duas casas decimais: %q", texto)
	}
	for len(frac) < 2 { // "5" vira "50" (cinquenta centavos, não cinco)
		frac += "0"
	}
	// O sinal sai antes da conta: se ficasse em inteiro, "-3.01" viraria -300 + 1 = -299.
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

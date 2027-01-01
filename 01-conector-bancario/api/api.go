// Package api expõe o conector por HTTP e publica cada saldo lido para a Risk Engine.
package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"sync/atomic"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/resiliencia"
)

// Servidor é o adaptador HTTP de entrada (o "driving adapter" do Ports & Adapters).
type Servidor struct {
	Bancos     map[string]conector.Banco
	Publicador PublicadorDeSaldos
	Metricas   *resiliencia.Metricas
	PrazoTotal time.Duration // prazo de cada requisição, do começo ao fim, com todos os retries
	Log        *slog.Logger
}

func (s *Servidor) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/contas/{banco}/{conta}/saldo", s.saldo)
	mux.HandleFunc("POST /v1/pagamentos", s.pagar)
	mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, _ *http.Request) { s.Metricas.EscreverPrometheus(w) })
	mux.HandleFunc("GET /saude", func(w http.ResponseWriter, _ *http.Request) { w.Write([]byte("ok")) })
	return s.comTrace(mux)
}

// comTrace lê o traceparent de quem chamou (ou cria um) e o coloca no contexto, para que
// as chamadas aos bancos e os logs carreguem o mesmo identificador.
func (s *Servidor) comTrace(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		tp := r.Header.Get("traceparent")
		if tp == "" {
			tp = conector.NovoTraceparent()
		}
		w.Header().Set("traceparent", tp)
		ctx, cancelar := context.WithTimeout(conector.ComTrace(r.Context(), tp), s.PrazoTotal)
		defer cancelar()
		h.ServeHTTP(w, r.WithContext(ctx))
	})
}

func (s *Servidor) saldo(w http.ResponseWriter, r *http.Request) {
	banco, ok := s.Bancos[r.PathValue("banco")]
	if !ok {
		problema(w, http.StatusNotFound, "banco-desconhecido", "Banco desconhecido", r.PathValue("banco"))
		return
	}
	saldo, err := banco.LerSaldo(r.Context(), r.PathValue("conta"))
	if err != nil {
		s.responderFalha(w, err)
		return
	}
	// Publica para a Risk Engine sem esperar: quem pediu o saldo não deve ficar mais lento
	// porque a Risk Engine está lenta. Ver PublicadorHTTP.
	s.Publicador.Publicar(saldo)
	escreverJSON(w, http.StatusOK, saldo)
}

func (s *Servidor) pagar(w http.ResponseWriter, r *http.Request) {
	var p conector.PedidoDePagamento
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil || p.Centavos <= 0 || p.Referencia == "" {
		problema(w, http.StatusBadRequest, "pedido-invalido", "Pedido inválido", "banco, conta, centavos > 0 e referencia são obrigatórios")
		return
	}
	banco, ok := s.Bancos[p.Banco]
	if !ok {
		problema(w, http.StatusNotFound, "banco-desconhecido", "Banco desconhecido", p.Banco)
		return
	}
	recibo, err := banco.Pagar(r.Context(), p)
	if err != nil {
		s.responderFalha(w, err)
		return
	}
	escreverJSON(w, http.StatusCreated, recibo)
}

// <regiao responder-falha>

// responderFalha traduz a classificação interna para HTTP. Quem chama o conector (a API de
// pagamentos) precisa saber a diferença entre "não deu, tente depois" (503), "não vai dar" (422)
// e "não sei o que aconteceu" (504 com tipo resultado-desconhecido), porque cada um pede uma
// ação diferente do lado de lá.
func (s *Servidor) responderFalha(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, conector.ErrCircuitoAberto), errors.Is(err, conector.ErrAnteparoCheio):
		w.Header().Set("Retry-After", "2")
		problema(w, http.StatusServiceUnavailable, "banco-protegido", "Banco temporariamente protegido", err.Error())
	case conector.Tipo(err) == conector.Transitoria:
		w.Header().Set("Retry-After", "1")
		problema(w, http.StatusServiceUnavailable, "banco-indisponivel", "Banco indisponível", err.Error())
	case conector.Tipo(err) == conector.Ambigua:
		problema(w, http.StatusGatewayTimeout, "resultado-desconhecido",
			"Não foi possível confirmar se o banco executou o pagamento",
			"Não repita com outra referência. Consulte o status ou aguarde o webhook/reconciliação. "+err.Error())
	default:
		problema(w, http.StatusUnprocessableEntity, "recusado-pelo-banco", "Recusado pelo banco", err.Error())
	}
}

// </regiao responder-falha>

// problema escreve um erro no formato Problem Details (RFC 9457), o padrão de mercado para
// erros em APIs HTTP. O campo "type" é estável e serve para o cliente decidir o que fazer.
func problema(w http.ResponseWriter, status int, tipo, titulo, detalhe string) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"type": "https://exemplos.local/problemas/" + tipo, "title": titulo, "status": status, "detail": detalhe,
	})
}

func escreverJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// ================================================================ Publicação para a Risk Engine

// PublicadorDeSaldos é a porta de saída para a ingestão na Risk Engine.
type PublicadorDeSaldos interface{ Publicar(conector.Saldo) }

// NaoPublica descarta tudo (usado quando não há Risk Engine configurada).
type NaoPublica struct{}

func (NaoPublica) Publicar(conector.Saldo) {}

// SaldoLido é o evento que a Risk Engine recebe. O formato é um contrato entre os dois
// serviços: mudar um nome de campo aqui quebra a ingestão do outro lado.
type SaldoLido struct {
	IDEvento           string    `json:"id_evento"`
	Banco              string    `json:"banco"`
	Conta              string    `json:"conta"`
	DisponivelCentavos int64     `json:"disponivel_centavos"`
	LidoEm             time.Time `json:"lido_em"`
}

// <regiao publicador>

// PublicadorHTTP manda os saldos para a Risk Engine em segundo plano, por uma fila em memória
// com capacidade fixa. Quando a fila enche, descarta e conta (Descartados), em vez de bloquear
// quem leu o saldo. É uma escolha consciente: um saldo perdido só deixa a Risk Engine com um
// dado mais velho, e ela sabe lidar com isso pedindo uma leitura nova.
//
// Em produção este papel costuma ser de um tópico Kafka/Redpanda (o docker-compose tem um).
// A fila em memória perde dados se o processo cair; o tópico não.
type PublicadorHTTP struct {
	URL         string
	fila        chan SaldoLido
	cliente     *http.Client
	Descartados atomic.Int64
	Entregues   atomic.Int64
	log         *slog.Logger
}

func NovoPublicadorHTTP(url string, capacidade int, log *slog.Logger) *PublicadorHTTP {
	p := &PublicadorHTTP{URL: url, fila: make(chan SaldoLido, capacidade), cliente: &http.Client{Timeout: 2 * time.Second}, log: log}
	go p.trabalhar()
	return p
}

func (p *PublicadorHTTP) Publicar(s conector.Saldo) {
	ev := SaldoLido{IDEvento: fmt.Sprintf("%s:%s:%d", s.Banco, s.Conta, s.LidoEm.UnixNano()),
		Banco: s.Banco, Conta: s.Conta, DisponivelCentavos: s.DisponivelCentavos, LidoEm: s.LidoEm}
	select {
	case p.fila <- ev:
	default:
		p.Descartados.Add(1)
	}
}

// </regiao publicador>

func (p *PublicadorHTTP) trabalhar() {
	for ev := range p.fila {
		corpo, _ := json.Marshal(ev)
		resp, err := p.cliente.Post(p.URL+"/v1/ingestao/saldos", "application/json", bytes.NewReader(corpo))
		if err != nil {
			p.log.Warn("ingestão na Risk Engine falhou", "erro", err)
			continue
		}
		resp.Body.Close()
		if resp.StatusCode < 300 {
			p.Entregues.Add(1)
		}
	}
}

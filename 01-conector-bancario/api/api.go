// Package api expõe o conector por HTTP e publica cada saldo lido para a Risk Engine.
//
// Do lado de dentro, só conhece a porta conector.Banco (já decorada pela resiliencia) e as
// falhas classificadas; do lado de fora, fala o contrato da seção 4.5 da ESPECIFICACAO.md:
// GET /v1/contas/{banco}/{conta}/saldo, POST /v1/pagamentos, erros em Problem Details e o
// cabeçalho traceparent. O publicador de saldos manda o evento SaldoLido (seção 4.1) para a
// Risk Engine (exemplo 02). cmd/conector monta tudo isto; api_test.go testa os contratos.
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

// Servidor é o adaptador HTTP de entrada (o "driving adapter" do Ports & Adapters): traduz
// HTTP para chamadas na porta Banco, do mesmo jeito que os adaptadores traduzem a porta para
// o HTTP de cada banco, só que no sentido contrário.
type Servidor struct {
	Bancos     map[string]conector.Banco // pelo nome ("aurora"...), cada um já com a resiliência montada
	Publicador PublicadorDeSaldos
	Metricas   *resiliencia.Metricas
	PrazoTotal time.Duration // prazo de cada requisição, do começo ao fim, com todos os retries
	Log        *slog.Logger
}

// Handler monta as rotas. Desde o Go 1.22, o ServeMux aceita método e curingas no padrão
// ("GET /v1/contas/{banco}/..."), lidos depois com r.PathValue("banco").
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
		// Devolve o traceparent na resposta: quem chamou pode citar o id num chamado de suporte.
		w.Header().Set("traceparent", tp)
		// O prazo total nasce aqui, uma vez por requisição, e desce por todas as camadas pelo
		// contexto. O Retry lê esse prazo para não dormir além dele; o Timeout por tentativa
		// nunca passa dele, porque um contexto filho não vive mais que o pai.
		ctx, cancelar := context.WithTimeout(conector.ComTrace(r.Context(), tp), s.PrazoTotal)
		defer cancelar()
		h.ServeHTTP(w, r.WithContext(ctx))
	})
}

// saldo atende GET /v1/contas/{banco}/{conta}/saldo: lê, publica para a Risk Engine e responde.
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

// pagar atende POST /v1/pagamentos. Valida o mínimo (valor positivo e referência, sem a qual
// não há idempotência nem consulta) e passa para o banco. 201 aqui quer dizer "o banco
// recebeu", não "o dinheiro mudou de conta": a liquidação chega depois, por webhook.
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

// responderFalha traduz a classificação interna para HTTP. Quem chama o conector (a saga de
// transferência, exemplo 04) precisa saber a diferença entre "não deu, tente depois" (503), "não vai dar" (422)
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

// escreverJSON responde com status e corpo JSON. A ordem importa: cabeçalhos antes de
// WriteHeader, e WriteHeader antes do corpo; depois do primeiro byte, nada mais muda no cabeçalho.
func escreverJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// ================================================================ Publicação para a Risk Engine

// PublicadorDeSaldos é a porta de saída para a ingestão na Risk Engine. Ser uma interface deixa
// trocar o HTTP por Kafka (um dos exercícios) sem mexer no Servidor.
type PublicadorDeSaldos interface{ Publicar(conector.Saldo) }

// NaoPublica descarta tudo (usado quando não há Risk Engine configurada).
type NaoPublica struct{}

// Publicar não faz nada (é o "objeto nulo": evita um if publicador != nil no Servidor).
func (NaoPublica) Publicar(conector.Saldo) {}

// SaldoLido é o evento que a Risk Engine recebe. O formato é um contrato entre os dois
// serviços: mudar um nome de campo aqui quebra a ingestão do outro lado.
//
// IDEvento junta banco, conta e o instante da leitura: a mesma leitura publicada duas vezes
// tem o mesmo id, e a Risk Engine a reconhece como duplicada e responde {"aceito": false}.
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
	fila        chan SaldoLido // canal com buffer: a fila entre quem lê saldos e o trabalhador
	cliente     *http.Client
	Descartados atomic.Int64 // contadores atômicos: várias goroutines somam sem precisar de mutex
	Entregues   atomic.Int64
	log         *slog.Logger
}

// NovoPublicadorHTTP cria o publicador e já inicia o trabalhador em segundo plano. capacidade
// é o tamanho da fila: quantos saldos podem esperar enquanto a Risk Engine está lenta ou fora
// do ar (o cmd/conector usa 1.000). Passou disso, os novos são descartados.
func NovoPublicadorHTTP(url string, capacidade int, log *slog.Logger) *PublicadorHTTP {
	p := &PublicadorHTTP{URL: url, fila: make(chan SaldoLido, capacidade), cliente: &http.Client{Timeout: 2 * time.Second}, log: log}
	// go inicia uma goroutine: uma função rodando em paralelo, leve (alguns KB de pilha). Só
	// existe uma, então os saldos são entregues um de cada vez, na ordem em que entraram.
	go p.trabalhar()
	return p
}

// Publicar põe o saldo na fila e volta na hora, sem esperar a entrega.
func (p *PublicadorHTTP) Publicar(s conector.Saldo) {
	ev := SaldoLido{IDEvento: fmt.Sprintf("%s:%s:%d", s.Banco, s.Conta, s.LidoEm.UnixNano()),
		Banco: s.Banco, Conta: s.Conta, DisponivelCentavos: s.DisponivelCentavos, LidoEm: s.LidoEm}
	// select com default: tenta enfileirar sem bloquear. Fila cheia cai no default e descarta.
	select {
	case p.fila <- ev:
	default:
		p.Descartados.Add(1)
	}
}

// </regiao publicador>

// trabalhar consome a fila para sempre (range num canal só termina se o canal for fechado, e
// aqui ninguém fecha). Falhas de entrega são só registradas, sem retry: o próximo saldo lido
// substitui o perdido, e a Risk Engine pede uma leitura nova quando o dado fica velho.
func (p *PublicadorHTTP) trabalhar() {
	for ev := range p.fila {
		corpo, _ := json.Marshal(ev)
		resp, err := p.cliente.Post(p.URL+"/v1/ingestao/saldos", "application/json", bytes.NewReader(corpo))
		if err != nil {
			p.log.Warn("ingestão na Risk Engine falhou", "erro", err)
			continue
		}
		resp.Body.Close() // sem defer: estamos num laço, e o defer só rodaria quando a função acabasse
		if resp.StatusCode < 300 {
			p.Entregues.Add(1)
		}
	}
}

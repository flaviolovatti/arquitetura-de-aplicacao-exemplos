package simulador

import (
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sort"
	"sync"
	"time"
)

// Nomes dos bancos simulados. Cada um representa uma "família" de API que aparece no mercado:
//   - Aurora: API moderna, REST + JSON, valores em centavos e suporte a Idempotency-Key.
//   - Borealis: API no estilo Open Banking internacional, valores como texto decimal ("123.45"),
//     processamento assíncrono e SEM idempotência (repetir um POST cria outro pagamento).
//   - Cerrado: API legada que responde HTTP 200 para tudo e põe o erro num "código" no corpo,
//     com vírgula decimal ("1234,56") e deduplicação pelo NSU.
const (
	Aurora   = "aurora"
	Borealis = "borealis"
	Cerrado  = "cerrado"
)

// Status de um pagamento dentro do banco. Os webhooks avisam as mudanças entre eles.
const (
	StatusRecebido        = "RECEBIDO"
	StatusEmProcessamento = "EM_PROCESSAMENTO"
	StatusLiquidado       = "LIQUIDADO"
	StatusRejeitado       = "REJEITADO"
)

// Pagamento é o registro interno que o banco guarda. Os clientes nunca veem esta struct:
// cada banco devolve a sua própria representação.
type Pagamento struct {
	ID         string    `json:"id"`
	Banco      string    `json:"banco"`
	Conta      string    `json:"conta"`
	Centavos   int64     `json:"centavos"`
	Destino    string    `json:"destino"`
	Referencia string    `json:"referencia"` // EndToEndId: a referência que atravessa todos os sistemas
	Status     string    `json:"status"`
	CriadoEm   time.Time `json:"criado_em"`
}

// Config define o estado inicial do simulador.
type Config struct {
	Caos           map[string]Caos
	URLWebhook     string // para onde os bancos mandam avisos de status; vazio = não manda
	SegredoWebhook string // segredo compartilhado da assinatura HMAC
	CaosWebhook    CaosWebhook
	Semente        uint64 // semente dos sorteios, para demos reproduzíveis
	Log            *slog.Logger
}

// Servidor guarda contas, pagamentos e o caos dos três bancos.
type Servidor struct {
	mu         sync.Mutex
	saldos     map[string]map[string]int64 // banco -> conta -> centavos
	pagamentos []*Pagamento
	porChave   map[string]*Pagamento // chave de idempotência (Aurora) ou NSU (Cerrado) -> pagamento
	controles  map[string]*controleDeCaos
	sequencia  int
	cfg        Config
	emissor    *Emissor
	contagem   map[string]int // requisições recebidas por banco, útil para as demos
	log        *slog.Logger
}

// ContasIniciais é o "cadastro" dos bancos: as mesmas contas aparecem em todos os exemplos.
func ContasIniciais() map[string]map[string]int64 {
	return map[string]map[string]int64{
		Aurora:   {"ana-001": 150_000, "bruno-002": 8_000, "carla-003": 1_200_000},
		Borealis: {"ana-101": 50_000, "diego-102": 300_000},
		Cerrado:  {"ana-201": 20_000, "eva-202": 75_000},
	}
}

// Novo cria o simulador com as contas iniciais e o caos da configuração.
func Novo(cfg Config) *Servidor {
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	s := &Servidor{
		saldos:    ContasIniciais(),
		porChave:  map[string]*Pagamento{},
		controles: map[string]*controleDeCaos{},
		cfg:       cfg,
		contagem:  map[string]int{},
		log:       cfg.Log,
	}
	for i, banco := range []string{Aurora, Borealis, Cerrado} {
		s.controles[banco] = novoControle(cfg.Caos[banco], cfg.Semente+uint64(i)+1)
	}
	if cfg.URLWebhook != "" {
		s.emissor = NovoEmissor(cfg.URLWebhook, cfg.SegredoWebhook, cfg.CaosWebhook, cfg.Semente+99, cfg.Log)
	}
	return s
}

// Handler monta as rotas dos três bancos e da administração.
// Usa o roteador da biblioteca padrão (Go 1.22+), que já entende método e curingas.
func (s *Servidor) Handler() http.Handler {
	mux := http.NewServeMux()

	// Aurora
	mux.HandleFunc("GET /aurora/v1/contas/{conta}/saldo", s.comCaos(Aurora, s.auroraSaldo))
	mux.HandleFunc("POST /aurora/v1/pagamentos", s.comCaos(Aurora, s.auroraPagamento))
	// Borealis
	mux.HandleFunc("GET /borealis/api/accounts/{conta}/balances", s.comCaos(Borealis, s.borealisSaldo))
	mux.HandleFunc("POST /borealis/api/payments", s.comCaos(Borealis, s.borealisPagamento))
	mux.HandleFunc("GET /borealis/api/payments", s.comCaos(Borealis, s.borealisConsulta))
	// Cerrado
	mux.HandleFunc("GET /cerrado/saldo", s.comCaos(Cerrado, s.cerradoSaldo))
	mux.HandleFunc("POST /cerrado/transferencia", s.comCaos(Cerrado, s.cerradoPagamento))
	// Extrato de fim de dia no formato ISO 20022 camt.053 (usado pela reconciliação)
	mux.HandleFunc("GET /{banco}/extratos/{data}", s.extrato)

	// Administração: ver e mudar o caos, ver pagamentos
	mux.HandleFunc("GET /admin/caos", s.adminVerCaos)
	mux.HandleFunc("PUT /admin/caos/{banco}", s.adminDefinirCaos)
	mux.HandleFunc("GET /admin/pagamentos", s.adminPagamentos)
	return mux
}

// <regiao caos-middleware>

// comCaos é um middleware: antes do handler de verdade, sorteia o que o caos faz com esta
// requisição. O Cerrado, por ser legado, devolve erro como HTTP 200 + código no corpo.
func (s *Servidor) comCaos(banco string, h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		s.contagem[banco]++
		s.mu.Unlock()

		efeito, espera := s.controles[banco].sortear()
		if efeito == LimiteExcedido {
			if banco == Cerrado {
				escreverJSON(w, http.StatusOK, map[string]string{"codigo": "97", "mensagem": "EXCESSO DE REQUISICOES"})
				return
			}
			escreverLimite(w)
			return
		}
		if !aplicar(r.Context(), efeito, espera) {
			return // travou ou o cliente desistiu: ninguém vai ler a resposta
		}
		if efeito == ErroServidor {
			if banco == Cerrado {
				escreverJSON(w, http.StatusOK, map[string]string{"codigo": "99", "mensagem": "SISTEMA INDISPONIVEL"})
				return
			}
			http.Error(w, `{"erro":"instabilidade temporária"}`, http.StatusServiceUnavailable)
			return
		}
		if efeito == RespostaPerdida {
			// Executa o handler de verdade (o pagamento acontece), mas joga a resposta fora
			// e segura a conexão até o cliente desistir.
			h(httptest.NewRecorder(), r)
			<-r.Context().Done()
			return
		}
		h(w, r)
	}
}

// </regiao caos-middleware>

// Requisicoes devolve quantas requisições cada banco recebeu (as demos mostram isso para
// evidenciar "tempestades de retry").
func (s *Servidor) Requisicoes() map[string]int {
	s.mu.Lock()
	defer s.mu.Unlock()
	copia := make(map[string]int, len(s.contagem))
	for k, v := range s.contagem {
		copia[k] = v
	}
	return copia
}

// DefinirCaos muda o caos de um banco (o mesmo que o PUT /admin/caos/{banco}).
func (s *Servidor) DefinirCaos(banco string, c Caos) { s.controles[banco].definir(c) }

// Pagamentos devolve uma cópia dos pagamentos, em ordem de criação.
func (s *Servidor) Pagamentos() []Pagamento {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]Pagamento, 0, len(s.pagamentos))
	for _, p := range s.pagamentos {
		out = append(out, *p)
	}
	return out
}

// Saldo devolve o saldo atual de uma conta, em centavos.
func (s *Servidor) Saldo(banco, conta string) (int64, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	v, ok := s.saldos[banco][conta]
	return v, ok
}

// registrar cria o pagamento e debita a conta. Devolve o pagamento existente se a chave
// de deduplicação já foi vista. É aqui que mora a diferença entre os bancos: a Aurora passa
// a Idempotency-Key, o Cerrado passa o NSU e o Borealis não passa nada.
// Devolve também uma cópia tirada sob a trava: é ela que o handler usa para responder, porque
// o original continua sendo alterado pela goroutine que simula o processamento.
func (s *Servidor) registrar(banco, chave, conta string, centavos int64, destino, referencia string) (p *Pagamento, copia Pagamento, repetido bool, saldoOk bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if chave != "" {
		if existente, ok := s.porChave[banco+"|"+chave]; ok {
			return existente, *existente, true, true
		}
	}
	saldo, existe := s.saldos[banco][conta]
	s.sequencia++
	p = &Pagamento{
		ID: fmt.Sprintf("%s-%05d", banco[:3], s.sequencia), Banco: banco, Conta: conta, Centavos: centavos,
		Destino: destino, Referencia: referencia, Status: StatusRecebido, CriadoEm: time.Now().UTC(),
	}
	saldoOk = existe && saldo >= centavos
	if saldoOk {
		s.saldos[banco][conta] = saldo - centavos
	}
	s.pagamentos = append(s.pagamentos, p)
	if chave != "" {
		s.porChave[banco+"|"+chave] = p
	}
	return p, *p, false, saldoOk
}

// avancar simula o processamento assíncrono do banco e dispara os webhooks.
func (s *Servidor) avancar(p *Pagamento, final string) {
	s.mu.Lock()
	p.Status = final
	copia := *p
	s.mu.Unlock()
	if s.emissor != nil {
		s.emissor.EmitirCiclo(copia)
	}
}

func (s *Servidor) adminVerCaos(w http.ResponseWriter, _ *http.Request) {
	out := map[string]Caos{}
	for banco, c := range s.controles {
		out[banco] = c.atual()
	}
	escreverJSON(w, http.StatusOK, out)
}

func (s *Servidor) adminDefinirCaos(w http.ResponseWriter, r *http.Request) {
	banco := r.PathValue("banco")
	controle, ok := s.controles[banco]
	if !ok {
		http.Error(w, "banco desconhecido", http.StatusNotFound)
		return
	}
	var c Caos
	if err := json.NewDecoder(r.Body).Decode(&c); err != nil {
		http.Error(w, "json inválido: "+err.Error(), http.StatusBadRequest)
		return
	}
	controle.definir(c)
	s.log.Info("caos alterado", "banco", banco, "caos", c)
	escreverJSON(w, http.StatusOK, c)
}

func (s *Servidor) adminPagamentos(w http.ResponseWriter, _ *http.Request) {
	ps := s.Pagamentos()
	sort.Slice(ps, func(i, j int) bool { return ps[i].CriadoEm.Before(ps[j].CriadoEm) })
	escreverJSON(w, http.StatusOK, ps)
}

func escreverJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

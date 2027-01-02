// Este arquivo é o miolo do simulador: guarda o estado em memória (saldos, pagamentos,
// chaves de deduplicação), monta as rotas HTTP dos três bancos e da administração e
// embrulha cada handler com o middleware de caos (comCaos), que usa o sorteio de caos.go.
// Os handlers de cada banco estão em bancos.go; os webhooks disparados depois de cada
// pagamento, em webhooks.go; o extrato, em extrato.go.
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
// LIQUIDADO quer dizer que o dinheiro efetivamente saiu da conta e chegou ao destino
// (a "liquidação"); REJEITADO, que o banco recusou depois de ter aceitado o pedido.
const (
	StatusRecebido        = "RECEBIDO"
	StatusEmProcessamento = "EM_PROCESSAMENTO"
	StatusLiquidado       = "LIQUIDADO"
	StatusRejeitado       = "REJEITADO"
)

// Pagamento é o registro interno que o banco guarda. Os clientes nunca veem esta struct:
// cada banco devolve a sua própria representação.
type Pagamento struct {
	ID         string    `json:"id"` // id dado pelo banco (aur-00017); não confundir com a Referencia
	Banco      string    `json:"banco"`
	Conta      string    `json:"conta"`
	Centavos   int64     `json:"centavos"`
	Destino    string    `json:"destino"`
	Referencia string    `json:"referencia"` // EndToEndId: a referência que atravessa todos os sistemas
	Status     string    `json:"status"`     // um dos Status* acima
	CriadoEm   time.Time `json:"criado_em"`
	// semSaldo guarda a decisão tomada no registro (recusado por saldo ou conta inexistente).
	// Status só vira REJEITADO depois, na goroutine de avancar; a consulta do Cerrado precisa
	// da decisão já no instante seguinte. Minúsculo: fica fora do JSON do /admin/pagamentos.
	semSaldo bool
}

// Config define o estado inicial do simulador. O valor zero (Config{}) é válido: bancos sem
// caos, sem webhooks e com o logger padrão. É o que os testes usam.
type Config struct {
	Caos           map[string]Caos // caos inicial por banco; banco ausente = sem caos
	URLWebhook     string          // para onde os bancos mandam avisos de status; vazio = não manda
	SegredoWebhook string          // segredo compartilhado da assinatura HMAC
	CaosWebhook    CaosWebhook
	Semente        uint64 // semente dos sorteios, para demos reproduzíveis
	Log            *slog.Logger
}

// Servidor guarda contas, pagamentos e o caos dos três bancos. Tudo em memória: reiniciar o
// processo volta às contas iniciais. Cada requisição HTTP roda na sua própria goroutine
// (uma "thread leve" do Go), então os campos que mudam são protegidos por mu.
type Servidor struct {
	mu         sync.Mutex                  // protege saldos, pagamentos, porChave, sequencia e contagem
	saldos     map[string]map[string]int64 // banco -> conta -> centavos
	pagamentos []*Pagamento
	porChave   map[string]*Pagamento      // chave de idempotência (Aurora) ou NSU (Cerrado) -> pagamento
	controles  map[string]*controleDeCaos // só lido depois de Novo; cada controle tem a própria trava
	sequencia  int                        // quantos pagamentos já foram criados; vira o sufixo do ID (aur-00017)
	cfg        Config
	emissor    *Emissor       // nil quando não há URL de webhook: os bancos não avisam ninguém
	contagem   map[string]int // requisições recebidas por banco, útil para as demos
	log        *slog.Logger
}

// ContasIniciais é o "cadastro" dos bancos: as mesmas contas aparecem em todos os exemplos.
// Valores em centavos: 150_000 é R$ 1.500,00 (o _ é só um separador visual de dígitos).
// Devolve um mapa novo a cada chamada, para um servidor não alterar o saldo de outro.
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
	// Uma semente diferente por banco (Semente+1, +2, +3): assim o caos da Aurora não
	// "rouba" sorteios do Borealis, e mudar o tráfego de um banco não muda o que acontece
	// no outro. Ler um banco ausente do mapa devolve Caos{} (zero = sem caos).
	for i, banco := range []string{Aurora, Borealis, Cerrado} {
		s.controles[banco] = novoControle(cfg.Caos[banco], cfg.Semente+uint64(i)+1)
	}
	if cfg.URLWebhook != "" {
		// +99: mais uma semente separada, agora para o caos dos webhooks.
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
	mux.HandleFunc("GET /cerrado/consulta", s.comCaos(Cerrado, s.cerradoConsulta))
	// Extrato de fim de dia no formato ISO 20022 camt.053 (usado pela reconciliação).
	// Repare que o extrato NÃO passa por comCaos: o arquivo do fim do dia é o que a
	// reconciliação usa como verdade, e as demos dela não querem sorteio aqui.
	mux.HandleFunc("GET /{banco}/extratos/{data}", s.extrato)

	// Administração: ver e mudar o caos, ver pagamentos. Também sem caos: é o painel de
	// quem está testando, não parte do "banco".
	mux.HandleFunc("GET /admin/caos", s.adminVerCaos)
	mux.HandleFunc("PUT /admin/caos/{banco}", s.adminDefinirCaos)
	mux.HandleFunc("GET /admin/pagamentos", s.adminPagamentos)
	return mux
}

// <regiao caos-middleware>

// comCaos é um middleware: antes do handler de verdade, sorteia o que o caos faz com esta
// requisição. O Cerrado, por ser legado, devolve erro como HTTP 200 + código no corpo.
//
// Devolve uma função nova que "embrulha" h (uma closure: ela lembra de banco e h). Cada
// rota do banco é registrada já embrulhada, então nenhum handler precisa saber do caos.
func (s *Servidor) comCaos(banco string, h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		// Conta toda requisição, até as que vão levar 429: é assim que as demos mostram
		// uma "tempestade de retry" (muito mais requisições do que operações pedidas).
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
		// O erro vem DEPOIS da latência e ANTES do handler: o banco demorou, falhou e não
		// executou nada. É por isso que repetir depois de um 503 é seguro.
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
			// httptest.NewRecorder() é um ResponseWriter que só guarda em memória o que
			// o handler escreveu; ninguém o lê, então a resposta some.
			h(httptest.NewRecorder(), r)
			// Bloqueia até o cliente desistir: do lado dele, é idêntico a um travamento.
			// Sem isso o servidor fecharia a resposta vazia e o cliente veria um erro
			// imediato, não o timeout que acontece na vida real.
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

// DefinirCaos muda o caos de um banco (o mesmo que o PUT /admin/caos/{banco}). Usado pelas
// demos do conector, que mudam o caos sem passar por HTTP. Banco desconhecido causa pânico
// (mapa devolve nil), o que é aceitável para um método usado só em código de teste.
func (s *Servidor) DefinirCaos(banco string, c Caos) { s.controles[banco].definir(c) }

// Pagamentos devolve uma cópia dos pagamentos, em ordem de criação.
// Cópia, e não os ponteiros: quem recebe pode ler à vontade sem a trava, enquanto as
// goroutines de avancar continuam mudando o status dos originais.
func (s *Servidor) Pagamentos() []Pagamento {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]Pagamento, 0, len(s.pagamentos))
	for _, p := range s.pagamentos {
		out = append(out, *p) // *p copia a struct inteira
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

// <regiao registrar>

// registrar cria o pagamento e debita a conta. Devolve o pagamento existente se a chave
// de deduplicação já foi vista. É aqui que mora a diferença entre os bancos: a Aurora passa
// a Idempotency-Key, o Cerrado passa o NSU e o Borealis não passa nada.
// Devolve também uma cópia tirada sob a trava: é ela que o handler usa para responder, porque
// o original continua sendo alterado pela goroutine que simula o processamento.
//
// Tudo acontece sob uma trava só: checar a chave, checar o saldo, debitar e guardar. Se a
// checagem da chave e o registro ficassem em travas separadas, dois POSTs simultâneos com
// a mesma Idempotency-Key passariam os dois pela checagem e debitariam duas vezes.
//
// O pagamento é gravado mesmo sem saldo (para ser rejeitado depois pelo webhook) e o débito
// só acontece com saldo; rejeitar, portanto, não precisa devolver nada.
func (s *Servidor) registrar(banco, chave, conta string, centavos int64, destino, referencia string) (p *Pagamento, copia Pagamento, repetido bool, saldoOk bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	// A chave é prefixada pelo banco: a mesma chave em bancos diferentes são pedidos
	// diferentes. Chave vazia (Borealis, ou Aurora sem o cabeçalho) não deduplica.
	if chave != "" {
		if existente, ok := s.porChave[banco+"|"+chave]; ok {
			// Repetição: devolve o que já existe e não debita de novo. saldoOk=true só
			// para o handler não tratar a repetição como recusa.
			return existente, *existente, true, true
		}
	}
	saldo, existe := s.saldos[banco][conta]
	s.sequencia++
	p = &Pagamento{
		// ID do banco: três letras + sequência com 5 dígitos, ex.: aur-00017.
		ID: fmt.Sprintf("%s-%05d", banco[:3], s.sequencia), Banco: banco, Conta: conta, Centavos: centavos,
		Destino: destino, Referencia: referencia, Status: StatusRecebido, CriadoEm: time.Now().UTC(),
	}
	saldoOk = existe && saldo >= centavos // conta inexistente conta como "sem saldo"
	p.semSaldo = !saldoOk
	if saldoOk {
		s.saldos[banco][conta] = saldo - centavos
	}
	s.pagamentos = append(s.pagamentos, p)
	if chave != "" {
		s.porChave[banco+"|"+chave] = p
	}
	return p, *p, false, saldoOk
}

// </regiao registrar>

// avancar simula o processamento assíncrono do banco e dispara os webhooks.
// Os handlers a chamam com "go s.avancar(...)": go inicia a função numa goroutine nova e
// segue sem esperar, então a resposta HTTP sai antes de os webhooks serem enviados.
// O status interno pula direto de RECEBIDO para o final; o EM_PROCESSAMENTO existe só
// como evento de webhook (versão 2), gerado em GerarEnvios.
func (s *Servidor) avancar(p *Pagamento, final string) {
	s.mu.Lock()
	p.Status = final
	copia := *p
	// Solta a trava ANTES de enviar: a entrega faz HTTP e dorme entre tentativas. Com a
	// trava presa, o simulador inteiro pararia enquanto o receptor estivesse lento.
	s.mu.Unlock()
	if s.emissor != nil {
		s.emissor.EmitirCiclo(copia)
	}
}

// adminVerCaos atende GET /admin/caos: o caos em vigor de cada banco.
func (s *Servidor) adminVerCaos(w http.ResponseWriter, _ *http.Request) {
	out := map[string]Caos{}
	for banco, c := range s.controles {
		out[banco] = c.atual()
	}
	escreverJSON(w, http.StatusOK, out)
}

// adminDefinirCaos atende PUT /admin/caos/{banco}. O corpo substitui o caos inteiro:
// mandar só {"taxa_erro":0.5} zera a latência e as outras taxas daquele banco.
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

// adminPagamentos atende GET /admin/pagamentos: a visão interna de todos os bancos, útil
// para conferir numa demo quantas vezes um pagamento foi de fato executado.
func (s *Servidor) adminPagamentos(w http.ResponseWriter, _ *http.Request) {
	ps := s.Pagamentos()
	sort.Slice(ps, func(i, j int) bool { return ps[i].CriadoEm.Before(ps[j].CriadoEm) })
	escreverJSON(w, http.StatusOK, ps)
}

// escreverJSON responde com status e corpo JSON. A ordem é obrigatória em Go: cabeçalhos,
// depois WriteHeader, depois o corpo; cabeçalho definido depois do WriteHeader é ignorado.
func escreverJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v) // _ = ignora o erro: o cabeçalho já foi, não há o que fazer
}

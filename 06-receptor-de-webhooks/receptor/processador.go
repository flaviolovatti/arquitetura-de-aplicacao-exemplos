package receptor

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"
)

// <regiao inbox>

// Inbox registra os ids de evento já aceitos. É o par da outbox (exemplo 03): a outbox garante
// que o evento sai pelo menos uma vez; a inbox garante que ele é processado no máximo uma vez.
// Juntas dão o efeito de "exatamente uma vez" que nenhuma das duas dá sozinha.
//
// Em produção é uma tabela com chave primária no id do evento, gravada na MESMA transação do
// efeito (atualizar o pagamento). Aqui é um mapa em memória.
type Inbox interface {
	// Registrar devolve false se o id já foi visto.
	Registrar(idEvento string) bool
	// Esquecer remove o id (usado quando o evento vai para reprocessamento).
	Esquecer(idEvento string)
}

// </regiao inbox>

type InboxEmMemoria struct {
	mu     sync.Mutex
	vistos map[string]bool
}

func NovaInbox() *InboxEmMemoria { return &InboxEmMemoria{vistos: map[string]bool{}} }

func (i *InboxEmMemoria) Registrar(id string) bool {
	i.mu.Lock()
	defer i.mu.Unlock()
	if i.vistos[id] {
		return false
	}
	i.vistos[id] = true
	return true
}

func (i *InboxEmMemoria) Esquecer(id string) {
	i.mu.Lock()
	defer i.mu.Unlock()
	delete(i.vistos, id)
}

// Destino é o efeito de um evento aplicado: avisar a API de pagamentos, atualizar o ledger...
// Pode falhar, e é por isso que existe retry e DLQ.
type Destino func(ctx context.Context, ev Evento) error

// MensagemMorta é um evento que esgotou as tentativas.
type MensagemMorta struct {
	Evento     Evento    `json:"evento"`
	Erro       string    `json:"erro"`
	Tentativas int       `json:"tentativas"`
	Em         time.Time `json:"em"`
}

// Contadores para a demo e para /metrics.
type Contadores struct {
	Aceitos, Duplicados, Obsoletos, Invalidos, Aplicados, Falhas, Recusados503 atomic.Int64
}

// <regiao processador>

// Processador consome a fila interna com um número fixo de trabalhadores.
//
// A fila tem capacidade limitada de propósito. Quando enche, o HTTP responde 503 e o banco
// tenta de novo mais tarde (todo banco faz retry de webhook). Isso é backpressure: o sistema
// avisa que está cheio em vez de aceitar tudo e cair sem memória, ou de responder 200 para um
// evento que nunca vai processar.
type Processador struct {
	fila        chan Evento
	estados     *Estados
	destino     Destino
	tentativas  int
	mu          sync.Mutex
	mortas      []MensagemMorta
	Contadores  Contadores
	log         *slog.Logger
	trabalhando sync.WaitGroup
}

func NovoProcessador(capacidade, trabalhadores, tentativas int, estados *Estados, destino Destino, log *slog.Logger) *Processador {
	p := &Processador{fila: make(chan Evento, capacidade), estados: estados, destino: destino, tentativas: tentativas, log: log}
	for range trabalhadores {
		go p.trabalhar()
	}
	return p
}

// Enfileirar tenta colocar o evento na fila sem bloquear.
func (p *Processador) Enfileirar(ev Evento) bool {
	p.trabalhando.Add(1)
	select {
	case p.fila <- ev:
		return true
	default:
		p.trabalhando.Done()
		return false
	}
}

func (p *Processador) trabalhar() {
	for ev := range p.fila {
		p.processar(ev)
		p.trabalhando.Done()
	}
}

func (p *Processador) processar(ev Evento) {
	// Evento velho ou impossível: registra e para aqui, sem disparar efeito nenhum.
	if r, err := p.estados.Avaliar(ev); r != Aplicado {
		p.contar(r, err)
		return
	}
	var ultimoErro error
	tentativas := 0
	for tentativa := 1; tentativa <= p.tentativas; tentativa++ {
		tentativas = tentativa
		ctx, cancelar := context.WithTimeout(context.Background(), 2*time.Second)
		ultimoErro = p.destino(ctx, ev)
		cancelar()
		if ultimoErro == nil || errors.Is(ultimoErro, ErrDefinitivo) {
			break
		}
		time.Sleep(time.Duration(tentativa*tentativa) * 10 * time.Millisecond)
	}
	if ultimoErro != nil {
		// Esgotou: vai para a fila de mensagens mortas, com o erro, para alguém olhar.
		// O estado NÃO é aplicado, porque o efeito não aconteceu.
		p.Contadores.Falhas.Add(1)
		p.mu.Lock()
		p.mortas = append(p.mortas, MensagemMorta{Evento: ev, Erro: ultimoErro.Error(), Tentativas: tentativas, Em: time.Now()})
		p.mu.Unlock()
		return
	}
	p.contar(p.estados.Aplicar(ev))
}

func (p *Processador) contar(r Resultado, err error) {
	switch r {
	case Aplicado:
		p.Contadores.Aplicados.Add(1)
	case Obsoleto:
		p.Contadores.Obsoletos.Add(1)
	case Invalido:
		p.Contadores.Invalidos.Add(1)
		p.log.Warn("evento com transição inválida", "erro", err)
	}
}

// </regiao processador>

// Mortas devolve uma cópia da fila de mensagens mortas.
func (p *Processador) Mortas() []MensagemMorta {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]MensagemMorta(nil), p.mortas...)
}

// Reprocessar devolve as mensagens mortas para a fila (depois de o problema ser corrigido).
func (p *Processador) Reprocessar() int {
	p.mu.Lock()
	mortas := p.mortas
	p.mortas = nil
	p.mu.Unlock()
	n := 0
	for _, m := range mortas {
		if p.Enfileirar(m.Evento) {
			n++
		} else {
			p.mu.Lock()
			p.mortas = append(p.mortas, m)
			p.mu.Unlock()
		}
	}
	return n
}

// Esperar bloqueia até a fila esvaziar (para a demo e os testes).
func (p *Processador) Esperar() { p.trabalhando.Wait() }

var ErrFilaCheia = errors.New("fila cheia")

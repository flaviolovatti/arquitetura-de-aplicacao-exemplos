// Package simulador sobe três bancos fictícios (Aurora, Borealis e Cerrado) num único
// processo HTTP. Cada banco tem um formato de API diferente, do jeito que acontece na
// vida real, e um "caos" configurável: latência, erros, travamentos e limite de requisições.
//
// O simulador existe para que os outros exemplos possam ser testados contra algo que falha
// de verdade. Sem ele, todo retry, circuit breaker e timeout seria decorativo.
package simulador

import (
	"context"
	"math/rand/v2"
	"net/http"
	"sync"
	"time"
)

// Caos descreve o comportamento ruim de um banco. Todos os campos podem ser alterados em
// tempo de execução pelo endpoint PUT /admin/caos/{banco}, o que permite "ligar o caos"
// no meio de uma demo e ver o cliente reagir.
type Caos struct {
	LatenciaMs       int     `json:"latencia_ms"`        // latência base de cada resposta
	JitterMs         int     `json:"jitter_ms"`          // variação aleatória somada à latência
	TaxaErro         float64 `json:"taxa_erro"`          // 0..1: fração de respostas com erro do servidor
	TaxaTravamento   float64 `json:"taxa_travamento"`    // 0..1: fração de requisições que nunca respondem
	LimitePorSegundo int     `json:"limite_por_segundo"` // 0 = sem limite; acima disso o banco responde 429
	// TaxaRespostaPerdida: o banco EXECUTA a operação e a resposta se perde no caminho.
	// É o caso mais traiçoeiro: o cliente vê um timeout, mas o pagamento foi feito.
	TaxaRespostaPerdida float64 `json:"taxa_resposta_perdida"`
}

// Efeito é o que o caos decidiu para uma requisição específica.
type Efeito int

const (
	Normal Efeito = iota
	ErroServidor
	LimiteExcedido
	Travou
	RespostaPerdida
)

// controleDeCaos guarda o Caos de um banco e um balde de fichas (token bucket) para o limite
// de requisições. O mutex protege os dois, porque o admin pode mudar o caos enquanto o
// banco atende requisições concorrentes.
type controleDeCaos struct {
	mu          sync.Mutex
	caos        Caos
	fichas      float64
	ultimaRecar time.Time
	rnd         *rand.Rand
}

func novoControle(c Caos, semente uint64) *controleDeCaos {
	return &controleDeCaos{
		caos:        c,
		fichas:      float64(c.LimitePorSegundo),
		ultimaRecar: time.Now(),
		rnd:         rand.New(rand.NewPCG(semente, semente^0x9e3779b97f4a7c15)),
	}
}

func (c *controleDeCaos) atual() Caos {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.caos
}

func (c *controleDeCaos) definir(novo Caos) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.caos = novo
	c.fichas = float64(novo.LimitePorSegundo)
	c.ultimaRecar = time.Now()
}

// sortear decide o efeito desta requisição e quanto tempo ela deve demorar.
// A ordem importa: o limite de requisições é checado antes de qualquer outra coisa,
// porque um banco real recusa rápido (429) antes de gastar trabalho com a requisição.
func (c *controleDeCaos) sortear() (Efeito, time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()

	if c.caos.LimitePorSegundo > 0 {
		agora := time.Now()
		decorrido := agora.Sub(c.ultimaRecar).Seconds()
		c.ultimaRecar = agora
		c.fichas = min(float64(c.caos.LimitePorSegundo), c.fichas+decorrido*float64(c.caos.LimitePorSegundo))
		if c.fichas < 1 {
			return LimiteExcedido, 0
		}
		c.fichas--
	}

	espera := time.Duration(c.caos.LatenciaMs) * time.Millisecond
	if c.caos.JitterMs > 0 {
		espera += time.Duration(c.rnd.IntN(c.caos.JitterMs+1)) * time.Millisecond
	}
	sorteio := c.rnd.Float64()
	switch {
	case sorteio < c.caos.TaxaTravamento:
		return Travou, espera
	case sorteio < c.caos.TaxaTravamento+c.caos.TaxaErro:
		return ErroServidor, espera
	case sorteio < c.caos.TaxaTravamento+c.caos.TaxaErro+c.caos.TaxaRespostaPerdida:
		return RespostaPerdida, espera
	default:
		return Normal, espera
	}
}

// aplicar executa o efeito: espera a latência e, se o banco "travou", segura a requisição
// até o cliente desistir (o contexto da requisição é cancelado quando o cliente fecha a
// conexão). É exatamente esse caso que um cliente sem timeout não sobrevive.
// Devolve false se a requisição já terminou e o handler não deve escrever nada.
func aplicar(ctx context.Context, efeito Efeito, espera time.Duration) bool {
	if efeito == Travou {
		select {
		case <-ctx.Done():
		case <-time.After(2 * time.Minute):
		}
		return false
	}
	if espera > 0 {
		select {
		case <-ctx.Done():
			return false
		case <-time.After(espera):
		}
	}
	return true
}

// escreverLimite responde 429 com Retry-After, como a maioria das APIs bancárias faz.
func escreverLimite(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
	http.Error(w, `{"erro":"limite de requisições excedido"}`, http.StatusTooManyRequests)
}

// Package simulador sobe três bancos fictícios (Aurora, Borealis e Cerrado) num único
// processo HTTP. Cada banco tem um formato de API diferente, do jeito que acontece na
// vida real, e um "caos" configurável: latência, erros, travamentos e limite de requisições.
//
// O simulador existe para que os outros exemplos possam ser testados contra algo que falha
// de verdade. Sem ele, todo retry, circuit breaker e timeout seria decorativo.
//
// Como os arquivos se dividem:
//   - caos.go (este): o que pode dar errado numa requisição e o sorteio de cada efeito.
//   - servidor.go: rotas, estado em memória (saldos, pagamentos) e o middleware que aplica o caos.
//   - bancos.go: os handlers de cada banco, cada um com o seu formato de JSON e de erro.
//   - webhooks.go: avisos de status assinados com HMAC, com o caos próprio da entrega.
//   - extrato.go: o extrato de fim de dia em ISO 20022 camt.053, lido pela reconciliação (07).
//
// Quem usa: o conector (01) nos testes e na demo, o receptor de webhooks (06) e o processo
// cmd/bancos, que sobe tudo na porta 8081 para os exemplos rodarem juntos.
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

// Os efeitos possíveis. iota é o contador de constantes do Go: vale 0 na primeira linha do
// bloco e cresce 1 a cada linha, então Normal=0, ErroServidor=1 e assim por diante.
const (
	Normal          Efeito = iota // responde normalmente, depois da latência
	ErroServidor                  // 503 (ou código 99 no Cerrado): falhou ANTES de executar, repetir é seguro
	LimiteExcedido                // 429 (ou código 97 no Cerrado): nem tentou, espere e repita
	Travou                        // nunca responde: só um timeout do cliente o tira dali
	RespostaPerdida               // executou, mas a resposta não chega: o caso ambíguo
)

// controleDeCaos guarda o Caos de um banco e um balde de fichas (token bucket) para o limite
// de requisições. O mutex protege os dois, porque o admin pode mudar o caos enquanto o
// banco atende requisições concorrentes.
type controleDeCaos struct {
	mu          sync.Mutex // sync.Mutex: trava; só uma goroutine por vez entre Lock e Unlock
	caos        Caos
	fichas      float64    // fichas no balde agora; float porque a recarga é proporcional ao tempo
	ultimaRecar time.Time  // quando as fichas foram recalculadas pela última vez
	rnd         *rand.Rand // sorteador próprio deste banco, com semente fixa: demos reproduzíveis
}

// novoControle cria o controle de um banco com o balde cheio. A semente vem do Config: com a
// mesma semente, a mesma sequência de requisições sofre os mesmos efeitos (a menos da
// concorrência, que muda a ordem em que as goroutines sorteiam).
func novoControle(c Caos, semente uint64) *controleDeCaos {
	return &controleDeCaos{
		caos:        c,
		fichas:      float64(c.LimitePorSegundo),
		ultimaRecar: time.Now(),
		// PCG é um gerador pseudoaleatório que recebe duas sementes. A segunda é a primeira
		// misturada (XOR, ^) com uma constante qualquer de bits bem espalhados (a "razão áurea"
		// em 64 bits), só para as duas não serem iguais.
		rnd: rand.New(rand.NewPCG(semente, semente^0x9e3779b97f4a7c15)),
	}
}

// atual devolve uma cópia do caos em vigor (usada pelo GET /admin/caos).
func (c *controleDeCaos) atual() Caos {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.caos
}

// definir troca o caos inteiro (campos omitidos no JSON viram zero, ou seja, "desligado")
// e enche o balde de novo, para o novo limite valer a partir de agora.
func (c *controleDeCaos) definir(novo Caos) {
	c.mu.Lock()
	defer c.mu.Unlock() // defer: roda quando a função retornar, mesmo se houver pânico
	c.caos = novo
	c.fichas = float64(novo.LimitePorSegundo)
	c.ultimaRecar = time.Now()
}

// <regiao sortear>

// sortear decide o efeito desta requisição e quanto tempo ela deve demorar.
// A ordem importa: o limite de requisições é checado antes de qualquer outra coisa,
// porque um banco real recusa rápido (429) antes de gastar trabalho com a requisição.
func (c *controleDeCaos) sortear() (Efeito, time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()

	// Balde de fichas (token bucket): cabem no máximo LimitePorSegundo fichas; a cada segundo
	// entram LimitePorSegundo fichas; cada requisição gasta uma. Com limite 5, uma rajada de 5
	// passa de uma vez e a sexta, no mesmo instante, recebe 429. Em vez de um relógio que
	// enche o balde, a recarga é calculada na hora: tempo decorrido × taxa.
	if c.caos.LimitePorSegundo > 0 {
		agora := time.Now()
		decorrido := agora.Sub(c.ultimaRecar).Seconds()
		c.ultimaRecar = agora
		c.fichas = min(float64(c.caos.LimitePorSegundo), c.fichas+decorrido*float64(c.caos.LimitePorSegundo))
		if c.fichas < 1 {
			return LimiteExcedido, 0 // sem espera: a recusa por limite é instantânea
		}
		c.fichas--
	}

	espera := time.Duration(c.caos.LatenciaMs) * time.Millisecond
	if c.caos.JitterMs > 0 {
		// Jitter: um acréscimo sorteado entre 0 e JitterMs (IntN(n) vai de 0 a n-1, daí o +1).
		// Com latência fixa, todo cliente veria o mesmo tempo e um timeout mal escolhido
		// passaria sempre ou falharia sempre; com jitter aparece a "cauda" de lentidão real.
		espera += time.Duration(c.rnd.IntN(c.caos.JitterMs+1)) * time.Millisecond
	}
	// Um único sorteio entre 0 e 1 decide o efeito. As taxas são faixas encostadas uma na
	// outra: com travamento 0,05, erro 0,10 e perdida 0,15, [0; 0,05) trava, [0,05; 0,15) dá
	// erro, [0,15; 0,30) perde a resposta e o resto (70%) é normal. Por isso os efeitos são
	// mutuamente exclusivos e, se a soma passar de 1, nenhuma requisição é normal.
	// switch sem expressão: cada case é uma condição, e vale o primeiro verdadeiro.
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

// </regiao sortear>

// aplicar executa o efeito: espera a latência e, se o banco "travou", segura a requisição
// até o cliente desistir (o contexto da requisição é cancelado quando o cliente fecha a
// conexão). É exatamente esse caso que um cliente sem timeout não sobrevive.
// Devolve false se a requisição já terminou e o handler não deve escrever nada.
//
// context.Context: objeto que o servidor HTTP passa a cada requisição; ctx.Done() é um canal
// que fecha quando o cliente desiste (timeout, conexão fechada). É assim que o servidor
// percebe que não há mais ninguém esperando.
func aplicar(ctx context.Context, efeito Efeito, espera time.Duration) bool {
	if efeito == Travou {
		// select espera o primeiro dos canais que ficar pronto. O teto de 2 minutos só existe
		// para a goroutine não ficar presa para sempre se o cliente nunca desistir.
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
	// Retry-After em segundos: diz ao cliente quando vale a pena tentar de novo. Um bom
	// cliente espera isso em vez de repetir na hora (o que só gastaria mais fichas).
	w.Header().Set("Retry-After", "1")
	http.Error(w, `{"erro":"limite de requisições excedido"}`, http.StatusTooManyRequests)
}

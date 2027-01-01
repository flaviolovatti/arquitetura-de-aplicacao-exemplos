package resiliencia

import (
	"context"
	"errors"
	"math/rand/v2"
	"sync"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// ================================================================ Timeout

// <regiao timeout>

// Timeout limita o tempo de UMA tentativa. É diferente do prazo total, que vem do chamador
// no contexto: com prazo total de 2 s e timeout por tentativa de 600 ms, cabem até três
// tentativas. O menor dos dois sempre vence, porque context.WithTimeout respeita o pai.
type Timeout struct{ PorTentativa time.Duration }

func (t Timeout) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	ctx, cancelar := context.WithTimeout(ctx, t.PorTentativa)
	defer cancelar()
	err := f(ctx)
	if err != nil && errors.Is(ctx.Err(), context.DeadlineExceeded) {
		// O adaptador já classificou (transitória num GET, ambígua num POST); só acrescentamos o motivo.
		var falha *conector.Falha
		if errors.As(err, &falha) {
			falha.Motivo = "timeout de " + t.PorTentativa.String() + " (" + falha.Motivo + ")"
		}
	}
	return err
}

// </regiao timeout>

// ================================================================ Retry

// <regiao retry>

// Retry repete chamadas que falharam de forma transitória, com backoff exponencial e
// "full jitter": a espera da tentativa n é um valor aleatório entre 0 e min(Teto, Base·2ⁿ).
// O jitter importa tanto quanto o backoff: sem ele, mil clientes que falharam juntos
// tentam de novo juntos, no mesmo milissegundo, e derrubam o banco outra vez.
type Retry struct {
	Tentativas int
	Base, Teto time.Duration
	// Ingenuo liga o comportamento errado, para a demo: repete qualquer erro, inclusive
	// os ambíguos e os definitivos. É o que produz pagamentos duplicados.
	Ingenuo bool
	sorteio *rand.Rand
	mu      sync.Mutex
}

func (r *Retry) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	var err error
	for tentativa := 0; tentativa < r.Tentativas; tentativa++ {
		if err = f(ctx); err == nil || !r.deveRepetir(op, err) {
			return err
		}
		if tentativa == r.Tentativas-1 {
			break
		}
		espera := r.espera(tentativa, err)
		// Não adianta esperar além do prazo do chamador: desiste já, com o último erro.
		if prazo, ok := ctx.Deadline(); ok && time.Until(prazo) < espera {
			return err
		}
		select {
		case <-ctx.Done():
			return err
		case <-time.After(espera):
		}
	}
	return err
}

func (r *Retry) deveRepetir(op Operacao, err error) bool {
	if r.Ingenuo {
		return true
	}
	// Proteções não são repetidas: o circuito aberto e o anteparo cheio existem para aliviar
	// o banco, e um retry imediato anularia o efeito.
	if errors.Is(err, conector.ErrCircuitoAberto) || errors.Is(err, conector.ErrAnteparoCheio) {
		return false
	}
	switch conector.Tipo(err) {
	case conector.Transitoria:
		// Transitória quer dizer "o banco não executou". Isso vale mesmo para pagamento em
		// banco sem idempotência: um 503 ou uma conexão recusada não pagou nada.
		return true
	case conector.Ambigua:
		// Ambígua só se repete quando o banco garante idempotência. Nos outros casos, quem
		// resolve é o decorador ResolverAmbiguidade, consultando antes.
		return op.Idempotente
	default:
		return false
	}
}

func (r *Retry) espera(tentativa int, err error) time.Duration {
	var falha *conector.Falha
	if errors.As(err, &falha) && falha.RetryAfter > 0 {
		return min(falha.RetryAfter, r.Teto) // o banco disse quanto esperar: obedeça
	}
	teto := min(r.Teto, r.Base<<tentativa)
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.sorteio == nil {
		r.sorteio = rand.New(rand.NewPCG(uint64(time.Now().UnixNano()), 1))
	}
	return time.Duration(r.sorteio.Int64N(int64(teto) + 1))
}

// </regiao retry>

// ================================================================ Anteparo (bulkhead)

// Anteparo limita quantas chamadas simultâneas um banco pode ter. O nome vem dos
// compartimentos estanques de um navio: se o Cerrado ficar lento, ele ocupa no máximo N
// goroutines, e Aurora e Borealis continuam atendendo. Sem anteparo, um banco lento
// consome todas as conexões e derruba o conector inteiro.
type Anteparo struct {
	vagas chan struct{}
}

func NovoAnteparo(max int) *Anteparo { return &Anteparo{vagas: make(chan struct{}, max)} }

func (a *Anteparo) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	select {
	case a.vagas <- struct{}{}:
		defer func() { <-a.vagas }()
		return f(ctx)
	default:
		// Falha rápido em vez de enfileirar: uma fila escondida aqui só transforma
		// sobrecarga em latência, e a latência vira timeout lá em cima.
		return conector.ErrAnteparoCheio
	}
}

// ================================================================ Limitador (token bucket)

// Limitador respeita, do nosso lado, o limite de requisições do banco. É mais barato esperar
// alguns milissegundos aqui do que receber um 429 e esperar o Retry-After inteiro.
type Limitador struct {
	mu        sync.Mutex
	porSeg    float64
	fichas    float64
	ultimaVez time.Time
}

func NovoLimitador(porSegundo int) *Limitador {
	return &Limitador{porSeg: float64(porSegundo), fichas: float64(porSegundo), ultimaVez: time.Now()}
}

func (l *Limitador) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	for {
		espera := l.reservar()
		if espera == 0 {
			return f(ctx)
		}
		select {
		case <-ctx.Done():
			return &conector.Falha{Tipo: conector.Transitoria, Banco: op.Banco, Motivo: "prazo acabou esperando o limitador", Causa: ctx.Err()}
		case <-time.After(espera):
		}
	}
}

func (l *Limitador) reservar() time.Duration {
	l.mu.Lock()
	defer l.mu.Unlock()
	agora := time.Now()
	l.fichas = min(l.porSeg, l.fichas+agora.Sub(l.ultimaVez).Seconds()*l.porSeg)
	l.ultimaVez = agora
	if l.fichas >= 1 {
		l.fichas--
		return 0
	}
	return time.Duration((1 - l.fichas) / l.porSeg * float64(time.Second))
}

// ================================================================ Pilha

// Pilha combina políticas: a primeira é a mais externa.
type Pilha []Politica

func (p Pilha) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	if len(p) == 0 {
		return f(ctx)
	}
	return p[0].Executar(ctx, op, func(ctx context.Context) error {
		return p[1:].Executar(ctx, op, f)
	})
}

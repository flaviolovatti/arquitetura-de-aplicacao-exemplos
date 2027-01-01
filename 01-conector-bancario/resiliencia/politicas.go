// politicas.go: as políticas "simples" de resiliência, cada uma com uma responsabilidade:
// Timeout (tempo de uma tentativa), Retry (repetir o que é seguro), Anteparo (chamadas
// simultâneas), Limitador (chamadas por segundo) e Pilha (empilhar políticas). O Disjuntor
// e o ResolverAmbiguidade estão em disjuntor.go; a ordem em que tudo é empilhado, em montagem.go.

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

// Executar roda f com um contexto que expira em PorTentativa. Quando expira, a requisição
// HTTP lá embaixo é abortada e o adaptador devolve a falha já classificada.
func (t Timeout) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	ctx, cancelar := context.WithTimeout(ctx, t.PorTentativa)
	// cancelar libera o temporizador do contexto assim que a tentativa acaba. Esquecer isso
	// não quebra nada na hora, mas vaza recursos até o prazo vencer (o go vet avisa).
	defer cancelar()
	err := f(ctx)
	// ctx.Err() diz POR QUE o contexto terminou. Só acrescentamos "timeout" quando foi o
	// prazo; um cancelamento de quem chamou (context.Canceled) não é timeout.
	if err != nil && errors.Is(ctx.Err(), context.DeadlineExceeded) {
		// O adaptador já classificou (transitória num GET, ambígua num POST); só acrescentamos o motivo.
		var falha *conector.Falha
		// Altera a Falha no lugar (é um ponteiro): ela foi criada nesta tentativa pelo
		// adaptador e ninguém mais a usa, então não há corrida.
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
	sorteio *rand.Rand // gerador de números aleatórios, criado na primeira espera
	mu      sync.Mutex // o mesmo Retry atende várias goroutines; rand.Rand não é seguro para isso
}

// Executar chama f até Tentativas vezes (Tentativas = total, contando a primeira), parando
// no primeiro sucesso, no primeiro erro que não deve ser repetido ou quando o prazo acabar.
// Devolve sempre o último erro, para que quem chama saiba por que desistimos.
func (r *Retry) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	var err error
	for tentativa := 0; tentativa < r.Tentativas; tentativa++ {
		if err = f(ctx); err == nil || !r.deveRepetir(op, err) {
			return err
		}
		// Última tentativa: não há por que esperar antes de desistir.
		if tentativa == r.Tentativas-1 {
			break
		}
		espera := r.espera(tentativa, err)
		// Não adianta esperar além do prazo do chamador: desiste já, com o último erro.
		if prazo, ok := ctx.Deadline(); ok && time.Until(prazo) < espera {
			return err
		}
		// select espera o primeiro canal que ficar pronto: ou o contexto foi cancelado (quem
		// chamou desistiu, então paramos já), ou o tempo de espera passou (time.After devolve
		// um canal que recebe um valor depois de espera).
		select {
		case <-ctx.Done():
			return err
		case <-time.After(espera):
		}
	}
	return err
}

// deveRepetir é o coração do retry: decide, pela classificação do erro, se repetir é seguro.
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

// espera calcula quanto dormir antes da próxima tentativa. Com Base 100 ms e Teto 1 s, o
// teto do sorteio é 100 ms, 200 ms, 400 ms, 800 ms, 1 s, 1 s...; a espera real é um valor
// aleatório entre 0 e esse teto ("full jitter").
func (r *Retry) espera(tentativa int, err error) time.Duration {
	var falha *conector.Falha
	if errors.As(err, &falha) && falha.RetryAfter > 0 {
		return min(falha.RetryAfter, r.Teto) // o banco disse quanto esperar: obedeça
	}
	// Base<<tentativa é Base·2^tentativa (deslocar bits à esquerda dobra o valor).
	teto := min(r.Teto, r.Base<<tentativa)
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.sorteio == nil {
		// Semente pelo relógio: cada processo sorteia uma sequência diferente. Com a mesma
		// semente em todos os clientes, o jitter seria igual em todos e não espalharia nada.
		r.sorteio = rand.New(rand.NewPCG(uint64(time.Now().UnixNano()), 1))
	}
	// Int64N(n) sorteia de 0 a n-1; o +1 inclui o próprio teto no intervalo.
	return time.Duration(r.sorteio.Int64N(int64(teto) + 1))
}

// </regiao retry>

// ================================================================ Anteparo (bulkhead)

// Anteparo limita quantas chamadas simultâneas um banco pode ter. O nome vem dos
// compartimentos estanques de um navio: se o Cerrado ficar lento, ele ocupa no máximo N
// goroutines, e Aurora e Borealis continuam atendendo. Sem anteparo, um banco lento
// consome todas as conexões e derruba o conector inteiro.
//
// A implementação é um semáforo feito com um canal com buffer: cada chamada em andamento
// ocupa uma posição do buffer, e o tamanho do buffer é o máximo de chamadas simultâneas.
type Anteparo struct {
	vagas chan struct{} // struct{} não ocupa memória: só a posição no buffer importa
}

// NovoAnteparo cria um anteparo com max vagas.
func NovoAnteparo(max int) *Anteparo { return &Anteparo{vagas: make(chan struct{}, max)} }

// Executar chama f se houver vaga e devolve ErrAnteparoCheio na hora se não houver.
func (a *Anteparo) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	// select com default: tenta ocupar uma vaga sem bloquear. Se o buffer estiver cheio, o
	// envio não pode acontecer agora e o select cai no default.
	select {
	case a.vagas <- struct{}{}:
		// Devolve a vaga ao terminar, por qualquer caminho (inclusive pânico dentro de f).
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
//
// Algoritmo do balde de fichas (token bucket): o balde comporta porSeg fichas e é reabastecido
// continuamente, à razão de porSeg por segundo; cada chamada gasta uma ficha. Sem ficha, a
// chamada espera a próxima. Com 10/s, uma rajada de 40 passa 10 na hora e as outras 30 saem
// espaçadas de 100 ms, terminando em uns 3 s: é o p99 de 3,12 s do cenário D da demo.
type Limitador struct {
	mu        sync.Mutex
	porSeg    float64
	fichas    float64   // fichas disponíveis agora; fracionário porque o reabastecimento é contínuo
	ultimaVez time.Time // última vez que o balde foi reabastecido
}

// NovoLimitador cria um limitador que começa com o balde cheio (permite uma rajada inicial).
func NovoLimitador(porSegundo int) *Limitador {
	return &Limitador{porSeg: float64(porSegundo), fichas: float64(porSegundo), ultimaVez: time.Now()}
}

// Executar espera uma ficha (ou o fim do prazo) e chama f. Diferente do anteparo, aqui a
// espera é o comportamento desejado: esperar 100 ms é melhor do que tomar um 429.
func (l *Limitador) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	// Laço porque, ao acordar, outra goroutine pode ter pegado a ficha antes: reserva de novo.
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

// reservar reabastece o balde pelo tempo decorrido e tenta pegar uma ficha. Devolve 0 se
// pegou, ou quanto falta para a próxima ficha existir.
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

// Pilha combina políticas: a primeira é a mais externa. Pilha{m, retry, timeout} equivale a
// m(retry(timeout(banco))): as métricas veem o resultado final, o retry repete o timeout,
// e o timeout vale para cada tentativa.
type Pilha []Politica

// Executar é recursivo: a primeira política recebe como "f" uma função que executa o resto da
// pilha (p[1:]). Quando a pilha acaba, chama o f verdadeiro, que é a chamada ao banco.
func (p Pilha) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	if len(p) == 0 {
		return f(ctx)
	}
	return p[0].Executar(ctx, op, func(ctx context.Context) error {
		return p[1:].Executar(ctx, op, f)
	})
}

// resiliencia_test.go: testes de unidade das políticas, sem rede nem simulador. Cada política
// recebe uma função falsa no lugar do banco, que conta quantas vezes foi chamada e devolve o
// erro que o teste quiser. Fica no mesmo pacote (package resiliencia) para poder usar partes
// não exportadas, como Retry.espera.

package resiliencia

import (
	"context"
	"errors"
	"math/rand/v2"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// Três falhas prontas, uma de cada tipo, usadas como "resposta do banco" nos testes.
var (
	transitoria = &conector.Falha{Tipo: conector.Transitoria, Banco: "x", Motivo: "503"}
	definitiva  = &conector.Falha{Tipo: conector.Definitiva, Banco: "x", Motivo: "saldo insuficiente"}
	ambigua     = &conector.Falha{Tipo: conector.Ambigua, Banco: "x", Motivo: "sem resposta"}
)

// contarChamadas devolve um "banco falso" que sempre responde err e um ponteiro para o número
// de vezes que foi chamado. A closure guarda n; o ponteiro deixa o teste ler o valor depois.
func contarChamadas(err error) (func(context.Context) error, *int) {
	n := 0
	return func(context.Context) error { n++; return err }, &n
}

// Garantia: o retry só repete o que não pode causar dano. Como prova: para cada tipo de erro
// (e banco idempotente ou não), conta as chamadas ao banco falso. 3 = repetiu até o fim,
// 1 = desistiu na primeira. O caso que evita pagar duas vezes é "ambígua em banco sem
// idempotência não repete". É um teste de tabela: cada linha vira um subteste com t.Run.
func TestRetryRepeteSoOQueESeguro(t *testing.T) {
	r := &Retry{Tentativas: 3, Base: time.Millisecond, Teto: time.Millisecond}
	casos := []struct {
		nome        string
		err         error
		idempotente bool
		esperado    int
	}{
		{"transitória repete", transitoria, false, 3},
		{"definitiva não repete", definitiva, true, 1},
		{"ambígua em banco sem idempotência não repete", ambigua, false, 1},
		{"ambígua em banco idempotente repete", ambigua, true, 3},
		{"circuito aberto não repete", conector.ErrCircuitoAberto, true, 1},
	}
	for _, c := range casos {
		t.Run(c.nome, func(t *testing.T) {
			f, n := contarChamadas(c.err)
			_ = r.Executar(context.Background(), Operacao{"x", "pagar", c.idempotente}, f)
			if *n != c.esperado {
				t.Fatalf("chamadas = %d, esperado %d", *n, c.esperado)
			}
		})
	}
}

// Garantia: o retry não dorme além do prazo de quem chamou. Como prova: o banco pede
// Retry-After de 1 s, mas o prazo é de 50 ms; o retry deve desistir logo, e não esperar 1 s.
func TestRetryNaoEsperaAlemDoPrazo(t *testing.T) {
	r := &Retry{Tentativas: 5, Base: time.Second, Teto: time.Second}
	ctx, cancelar := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancelar()
	inicio := time.Now()
	f, _ := contarChamadas(&conector.Falha{Tipo: conector.Transitoria, RetryAfter: time.Second})
	_ = r.Executar(ctx, Operacao{"x", "saldo", true}, f)
	if time.Since(inicio) > 200*time.Millisecond {
		t.Fatalf("o retry dormiu além do prazo do chamador: %s", time.Since(inicio))
	}
}

// Garantia: a espera sorteada nunca é negativa nem passa do Teto, em nenhuma tentativa (nem
// na 10ª, em que Base·2^10 já passaria muito do teto). Sorteia 100 vezes por tentativa.
func TestJitterFicaDentroDoTeto(t *testing.T) {
	r := &Retry{Base: 10 * time.Millisecond, Teto: 80 * time.Millisecond}
	for tentativa := range 10 {
		for range 100 {
			if e := r.espera(tentativa, transitoria); e < 0 || e > 80*time.Millisecond {
				t.Fatalf("espera fora do intervalo: %s", e)
			}
		}
	}
}

// Garantia: o disjuntor percorre a máquina de estados fechado → aberto → meio-aberto →
// fechado. Como prova: 3 falhas abrem; aberto recusa sem chamar o banco (n continua 0); com
// o relógio falso avançado além da pausa, a chamada de teste com sucesso fecha. O relógio
// falso deixa o teste instantâneo e determinístico, sem time.Sleep.
func TestDisjuntorAbreTestaEFecha(t *testing.T) {
	agora := time.Unix(0, 0)
	d := &Disjuntor{LimiarDeFalhas: 3, Pausa: 10 * time.Second, Agora: func() time.Time { return agora }}
	op := Operacao{"x", "saldo", true}
	falha := func(context.Context) error { return transitoria }
	sucesso := func(context.Context) error { return nil }

	for range 3 {
		_ = d.Executar(context.Background(), op, falha)
	}
	if d.Estado() != Aberto {
		t.Fatalf("esperava aberto, está %s", d.Estado())
	}
	f, n := contarChamadas(nil)
	if err := d.Executar(context.Background(), op, f); !errors.Is(err, conector.ErrCircuitoAberto) || *n != 0 {
		t.Fatal("aberto deveria recusar sem chamar o banco")
	}

	agora = agora.Add(11 * time.Second) // a pausa acabou
	if err := d.Executar(context.Background(), op, sucesso); err != nil || d.Estado() != Fechado {
		t.Fatalf("a chamada de teste com sucesso deveria fechar o circuito; estado=%s err=%v", d.Estado(), err)
	}
}

// Garantia: falhas definitivas (como saldo insuficiente) não abrem o circuito. Como prova: 10
// falhas definitivas seguidas, com limiar de 2, e o disjuntor continua fechado.
func TestDisjuntorNaoContaErroDoCliente(t *testing.T) {
	d := &Disjuntor{LimiarDeFalhas: 2, Pausa: time.Second}
	for range 10 {
		_ = d.Executar(context.Background(), Operacao{"x", "pagar", true}, func(context.Context) error { return definitiva })
	}
	if d.Estado() != Fechado {
		t.Fatal("saldo insuficiente é resposta de um banco saudável; não deveria abrir o circuito")
	}
}

// Garantia: o anteparo recusa na hora a chamada que passa do limite, em vez de enfileirar.
// Como prova: duas goroutines ocupam as duas vagas e ficam presas em <-liberar; a terceira
// chamada tem de voltar ErrAnteparoCheio. O WaitGroup garante que as duas já entraram antes
// da terceira (sem ele, o teste dependeria da sorte do escalonador).
func TestAnteparoRecusaAlemDoLimite(t *testing.T) {
	a := NovoAnteparo(2)
	liberar := make(chan struct{})
	var emAndamento sync.WaitGroup
	for range 2 {
		emAndamento.Add(1)
		go a.Executar(context.Background(), Operacao{}, func(context.Context) error {
			emAndamento.Done()
			<-liberar
			return nil
		})
	}
	emAndamento.Wait()
	if err := a.Executar(context.Background(), Operacao{}, func(context.Context) error { return nil }); !errors.Is(err, conector.ErrAnteparoCheio) {
		t.Fatalf("a terceira chamada deveria ser recusada, veio %v", err)
	}
	close(liberar)
}

// Garantia: o limitador segura as chamadas em vez de deixar passar mais que a taxa. Como
// prova: 30 chamadas a 20/s não podem terminar em menos de ~500 ms (o teste aceita 400 ms de
// folga para não falhar por imprecisão do relógio).
func TestLimitadorEspalhaAsChamadas(t *testing.T) {
	l := NovoLimitador(20)
	var n atomic.Int32
	inicio := time.Now()
	for range 30 {
		_ = l.Executar(context.Background(), Operacao{}, func(context.Context) error { n.Add(1); return nil })
	}
	// 20 fichas na largada + 10 a 20/s = pelo menos ~500 ms
	if d := time.Since(inicio); d < 400*time.Millisecond {
		t.Fatalf("30 chamadas a 20/s terminaram rápido demais: %s", d)
	}
}

// Garantia: as métricas usam memória limitada, por mais chamadas que o serviço atenda, e os
// percentis continuam certos. Como prova: 200 mil latências sorteadas entre 1 e 1000 ms
// (distribuição uniforme: p50 perto de 500 ms, p99 perto de 990 ms; semente fixa, para o
// teste dar sempre o mesmo resultado); o número de amostras guardadas não passa do teto e
// os percentis erram no máximo 3%.
func TestMetricasTemMemoriaLimitada(t *testing.T) {
	m := NovasMetricas(nil)
	sorteio := rand.New(rand.NewPCG(1, 2))
	for range 200_000 {
		m.registrarLatencia("x", "saldo", time.Duration(sorteio.IntN(1000)+1)*time.Millisecond)
	}
	if n := m.amostrasGuardadas("x", "saldo"); n > tamanhoDaJanela {
		t.Fatalf("guardou %d amostras; o teto é %d", n, tamanhoDaJanela)
	}
	for _, c := range []struct {
		p        float64
		esperado time.Duration
	}{{50, 500 * time.Millisecond}, {99, 990 * time.Millisecond}} {
		got := m.Percentil("x", "saldo", c.p)
		if d := got - c.esperado; d < -c.esperado*3/100 || d > c.esperado*3/100 {
			t.Errorf("p%.0f = %v, esperado %v ± 3%%", c.p, got, c.esperado)
		}
	}
}

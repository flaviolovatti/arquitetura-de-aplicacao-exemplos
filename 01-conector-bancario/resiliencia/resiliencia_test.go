package resiliencia

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

var (
	transitoria = &conector.Falha{Tipo: conector.Transitoria, Banco: "x", Motivo: "503"}
	definitiva  = &conector.Falha{Tipo: conector.Definitiva, Banco: "x", Motivo: "saldo insuficiente"}
	ambigua     = &conector.Falha{Tipo: conector.Ambigua, Banco: "x", Motivo: "sem resposta"}
)

func contarChamadas(err error) (func(context.Context) error, *int) {
	n := 0
	return func(context.Context) error { n++; return err }, &n
}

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

func TestDisjuntorNaoContaErroDoCliente(t *testing.T) {
	d := &Disjuntor{LimiarDeFalhas: 2, Pausa: time.Second}
	for range 10 {
		_ = d.Executar(context.Background(), Operacao{"x", "pagar", true}, func(context.Context) error { return definitiva })
	}
	if d.Estado() != Fechado {
		t.Fatal("saldo insuficiente é resposta de um banco saudável; não deveria abrir o circuito")
	}
}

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

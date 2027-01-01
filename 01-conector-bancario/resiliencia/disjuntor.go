package resiliencia

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// <regiao disjuntor>

// EstadoDoDisjuntor segue a máquina clássica do circuit breaker.
type EstadoDoDisjuntor int

const (
	Fechado    EstadoDoDisjuntor = iota // tudo passa; contamos falhas seguidas
	Aberto                              // nada passa; falha rápido até a pausa acabar
	MeioAberto                          // passa UMA chamada de teste; ela decide o próximo estado
)

func (e EstadoDoDisjuntor) String() string {
	return [...]string{"fechado", "aberto", "meio-aberto"}[e]
}

// Disjuntor para de chamar um banco que está falhando. Dois ganhos: o usuário recebe a
// recusa em microssegundos em vez de esperar um timeout, e o banco ganha fôlego para
// se recuperar em vez de receber ainda mais tráfego justamente quando está mal.
type Disjuntor struct {
	LimiarDeFalhas int           // falhas transitórias seguidas que abrem o circuito
	Pausa          time.Duration // quanto tempo fica aberto antes de testar de novo
	Agora          func() time.Time
	AoMudar        func(banco string, de, para EstadoDoDisjuntor) // para logs e métricas

	mu       sync.Mutex
	estado   EstadoDoDisjuntor
	falhas   int
	abertoEm time.Time
	testando bool
}

func (d *Disjuntor) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	if !d.permitir(op.Banco) {
		return conector.ErrCircuitoAberto
	}
	err := f(ctx)
	d.registrar(op.Banco, err)
	return err
}

func (d *Disjuntor) permitir(banco string) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	switch d.estado {
	case Aberto:
		if d.agora().Sub(d.abertoEm) < d.Pausa {
			return false
		}
		d.mudar(banco, MeioAberto)
		d.testando = true
		return true
	case MeioAberto:
		// Enquanto a chamada de teste não volta, as outras são recusadas.
		if d.testando {
			return false
		}
		d.testando = true
		return true
	default:
		return true
	}
}

func (d *Disjuntor) registrar(banco string, err error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	// Só falhas do banco contam. Um "saldo insuficiente" é uma resposta correta de um banco
	// saudável; contá-lo abriria o circuito por culpa do cliente.
	falhaDoBanco := err != nil && conector.Tipo(err) != conector.Definitiva && !errors.Is(err, conector.ErrAnteparoCheio)
	switch d.estado {
	case MeioAberto:
		d.testando = false
		if falhaDoBanco {
			d.abertoEm = d.agora()
			d.mudar(banco, Aberto)
		} else {
			d.falhas = 0
			d.mudar(banco, Fechado)
		}
	case Fechado:
		if !falhaDoBanco {
			d.falhas = 0
			return
		}
		d.falhas++
		if d.falhas >= d.LimiarDeFalhas {
			d.abertoEm = d.agora()
			d.mudar(banco, Aberto)
		}
	}
}

// </regiao disjuntor>

// Estado devolve o estado atual (para a API de saúde e para os testes).
func (d *Disjuntor) Estado() EstadoDoDisjuntor {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.estado
}

func (d *Disjuntor) mudar(banco string, para EstadoDoDisjuntor) {
	de := d.estado
	d.estado = para
	if d.AoMudar != nil && de != para {
		d.AoMudar(banco, de, para)
	}
}

func (d *Disjuntor) agora() time.Time {
	if d.Agora != nil {
		return d.Agora()
	}
	return time.Now()
}

// ================================================================ Resolver ambiguidade

// <regiao resolver-ambiguidade>

// ResolverAmbiguidade trata o pior caso de integração: o POST saiu, a resposta não voltou.
// Num banco sem idempotência, repetir pode pagar duas vezes. Então, antes de qualquer
// repetição, perguntamos ao banco se o pagamento existe:
//   - existe: devolvemos o recibo, e o pagamento está feito;
//   - não existe: convertemos a falha em transitória, e o Retry pode repetir com segurança.
//
// Limite conhecido: o banco pode ainda estar processando e o pagamento aparecer um instante
// depois da consulta. Por isso a consulta espera um pouco antes, e a reconciliação de fim de
// dia (exemplo 07) continua sendo a rede de segurança final.
type ResolverAmbiguidade struct {
	Banco          *Decorado
	EsperaConsulta time.Duration
}

func (r *ResolverAmbiguidade) Nome() string               { return r.Banco.Nome() }
func (r *ResolverAmbiguidade) PagamentoIdempotente() bool { return r.Banco.PagamentoIdempotente() }
func (r *ResolverAmbiguidade) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	return r.Banco.LerSaldo(ctx, conta)
}

func (r *ResolverAmbiguidade) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	recibo, err := r.Banco.Pagar(ctx, p)
	if err == nil || conector.Tipo(err) != conector.Ambigua || r.Banco.PagamentoIdempotente() {
		return recibo, err
	}
	time.Sleep(r.EsperaConsulta)
	// A consulta usa um contexto próprio e curto: o contexto original pode já ter expirado,
	// e é justamente agora que precisamos da resposta.
	ctxConsulta, cancelar := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
	defer cancelar()
	// A consulta é um GET, portanto idempotente: pode (e deve) ser repetida se falhar.
	var (
		existente   conector.Recibo
		achou       bool
		errConsulta error
	)
	for tentativa := 0; tentativa < 3; tentativa++ {
		existente, achou, errConsulta = r.Banco.ConsultarPagamento(ctxConsulta, p.Referencia)
		if errConsulta == nil || ctxConsulta.Err() != nil {
			break
		}
		time.Sleep(r.EsperaConsulta)
	}
	switch {
	case errConsulta != nil:
		return conector.Recibo{}, err // continua ambíguo: quem chamou precisa saber
	case achou:
		return existente, nil
	default:
		return conector.Recibo{}, &conector.Falha{Tipo: conector.Transitoria, Banco: p.Banco,
			Motivo: "confirmado que o banco não recebeu o pagamento", Causa: err}
	}
}

// </regiao resolver-ambiguidade>

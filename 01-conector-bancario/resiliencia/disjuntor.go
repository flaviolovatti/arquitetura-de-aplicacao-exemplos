// disjuntor.go: as duas políticas que guardam estado ou conversam com o banco por conta
// própria. O Disjuntor (circuit breaker) lembra as falhas recentes de um banco e para de
// chamá-lo quando ele está mal. O ResolverAmbiguidade, quando um pagamento fica sem
// resposta, consulta o banco antes de deixar o Retry (politicas.go) repetir. A montagem em
// montagem.go põe o resolver por fora do disjuntor, para que a consulta também seja protegida.

package resiliencia

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// <regiao disjuntor>

// EstadoDoDisjuntor segue a máquina clássica do circuit breaker. O nome vem do disjuntor
// elétrico: quando a corrente passa do limite, ele "abre" o circuito e nada mais passa.
type EstadoDoDisjuntor int

const (
	Fechado    EstadoDoDisjuntor = iota // tudo passa; contamos falhas seguidas
	Aberto                              // nada passa; falha rápido até a pausa acabar
	MeioAberto                          // passa UMA chamada de teste; ela decide o próximo estado
)

// String dá o nome do estado para logs. [...]string{...} é um array cujo tamanho o
// compilador conta; indexar pelo estado funciona porque os valores são 0, 1 e 2.
func (e EstadoDoDisjuntor) String() string {
	return [...]string{"fechado", "aberto", "meio-aberto"}[e]
}

// Disjuntor para de chamar um banco que está falhando. Dois ganhos: o usuário recebe a
// recusa em microssegundos em vez de esperar um timeout, e o banco ganha fôlego para
// se recuperar em vez de receber ainda mais tráfego justamente quando está mal.
//
// Cada banco tem o seu disjuntor (Montar cria um por banco): o Cerrado fora do ar abre o
// circuito do Cerrado, e a Aurora continua sendo chamada normalmente.
type Disjuntor struct {
	// LimiarDeFalhas: quantas falhas do banco seguidas (transitórias ou ambíguas) abrem o circuito.
	LimiarDeFalhas int
	// Pausa: quanto tempo fica aberto antes de deixar passar uma chamada de teste.
	Pausa time.Duration
	// Agora é o relógio; nil usa o real. Os testes trocam por um falso para não precisar dormir.
	Agora func() time.Time
	// AoMudar é avisado a cada troca de estado (a montagem usa para escrever um log).
	AoMudar func(banco string, de, para EstadoDoDisjuntor)

	// O estado é compartilhado por todas as goroutines que chamam o banco; o mutex garante
	// que duas delas não leiam e mudem o estado ao mesmo tempo (sem ele, go test -race acusaria a corrida).
	mu       sync.Mutex
	estado   EstadoDoDisjuntor // o valor zero é Fechado: um Disjuntor{} novo começa deixando passar
	falhas   int               // falhas seguidas no estado fechado
	abertoEm time.Time         // quando abriu, para saber se a pausa acabou
	testando bool              // no meio-aberto, se a chamada de teste ainda está em andamento
}

// Executar pergunta se pode chamar, chama e registra o resultado. O mutex NÃO fica travado
// durante a chamada ao banco (f): permitir e registrar travam e soltam cada um por si. Se
// travasse, as chamadas a um banco seriam feitas uma de cada vez.
func (d *Disjuntor) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	if !d.permitir(op.Banco) {
		return conector.ErrCircuitoAberto
	}
	err := f(ctx)
	d.registrar(op.Banco, err)
	return err
}

// permitir decide se esta chamada pode ir ao banco. A passagem de aberto para meio-aberto
// acontece aqui, "preguiçosamente": não há temporizador; a primeira chamada que chega depois
// da pausa vira a chamada de teste.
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

// registrar atualiza o estado com o resultado de uma chamada que foi ao banco.
func (d *Disjuntor) registrar(banco string, err error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	// Só falhas do banco contam. Um "saldo insuficiente" é uma resposta correta de um banco
	// saudável; contá-lo abriria o circuito por culpa do cliente.
	falhaDoBanco := err != nil && conector.Tipo(err) != conector.Definitiva && !errors.Is(err, conector.ErrAnteparoCheio)
	switch d.estado {
	case MeioAberto:
		// O resultado da chamada de teste decide sozinho: uma falha reabre (e a pausa recomeça),
		// um sucesso fecha e zera a contagem.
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

// Estado devolve o estado atual. Hoje só os testes o usam; uma rota de saúde poderia expô-lo.
func (d *Disjuntor) Estado() EstadoDoDisjuntor {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.estado
}

// mudar troca o estado e avisa AoMudar. Sempre chamada com o mutex travado. Atenção: o
// AoMudar roda com o mutex travado, então ele não pode chamar métodos do disjuntor (travaria).
func (d *Disjuntor) mudar(banco string, para EstadoDoDisjuntor) {
	de := d.estado
	d.estado = para
	if d.AoMudar != nil && de != para {
		d.AoMudar(banco, de, para)
	}
}

// agora usa o relógio injetado (testes) ou o relógio real.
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
//
// Diferente das outras políticas, ele não é uma Politica: é um conector.Banco que embrulha
// outro, porque precisa de uma operação a mais (ConsultarPagamento) além de "chamar f".
type ResolverAmbiguidade struct {
	Banco          *Decorado     // o banco já protegido (disjuntor, anteparo, timeout)
	EsperaConsulta time.Duration // pausa antes de consultar, para o banco terminar de processar
}

// Nome repassa o nome do banco.
func (r *ResolverAmbiguidade) Nome() string { return r.Banco.Nome() }

// PagamentoIdempotente repassa a resposta do banco.
func (r *ResolverAmbiguidade) PagamentoIdempotente() bool { return r.Banco.PagamentoIdempotente() }

// LerSaldo só repassa: leitura nunca é ambígua (repetir um GET não cria nada).
func (r *ResolverAmbiguidade) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	return r.Banco.LerSaldo(ctx, conta)
}

// Pagar tenta uma vez e, se a falha for ambígua num banco sem idempotência, consulta o banco
// para transformar "não sei" em "pagou" ou "não pagou".
func (r *ResolverAmbiguidade) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	recibo, err := r.Banco.Pagar(ctx, p)
	// Nos bancos idempotentes, a ambiguidade não precisa ser resolvida aqui: o Retry repete
	// com a mesma chave e o banco devolve o pagamento existente.
	if err == nil || conector.Tipo(err) != conector.Ambigua || r.Banco.PagamentoIdempotente() {
		return recibo, err
	}
	time.Sleep(r.EsperaConsulta)
	// A consulta usa um contexto próprio e curto: o contexto original pode já ter expirado,
	// e é justamente agora que precisamos da resposta.
	// WithoutCancel cria um contexto que mantém os valores de ctx (o traceparent), mas ignora
	// o prazo e o cancelamento dele; o WithTimeout põe um prazo novo, de 2 s, só para a consulta.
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
		// Para no primeiro sucesso ou quando os 2 s da consulta acabarem.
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
		// Embrulha a falha original (Causa) para o log contar a história toda: era ambígua,
		// e a consulta confirmou que o banco não tem o pagamento.
		return conector.Recibo{}, &conector.Falha{Tipo: conector.Transitoria, Banco: p.Banco,
			Motivo: "confirmado que o banco não recebeu o pagamento", Causa: err}
	}
}

// </regiao resolver-ambiguidade>

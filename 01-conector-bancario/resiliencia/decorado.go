// Package resiliencia tem os decoradores que protegem o conector (e os bancos) das falhas:
// timeout, retry com backoff e jitter, circuit breaker (disjuntor), bulkhead (anteparo),
// limitador de taxa e métricas.
//
// Todos seguem o mesmo molde: uma Politica recebe a operação e uma função, e decide se, quando
// e quantas vezes chamar a função. O tipo Decorado transforma qualquer Politica num
// conector.Banco, então as políticas se empilham como camadas de cebola, sem que nenhuma
// saiba qual banco está embaixo. É o padrão Decorator aplicado a resiliência.
//
// Bibliotecas de mercado fazem o mesmo (resilience4j em Java, Polly em .NET, failsafe-go em Go).
// Aqui está tudo escrito à mão para que cada decisão fique visível e comentada.
//
// Arquivos: decorado.go (este: o molde Politica e o Decorado), politicas.go (Timeout, Retry,
// Anteparo, Limitador e Pilha), disjuntor.go (Disjuntor e ResolverAmbiguidade) e montagem.go
// (Metricas e a função Montar, que empilha as camadas conforme o degrau escolhido).
package resiliencia

import (
	"context"
	"errors"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// Operacao descreve a chamada que a política está protegendo. As políticas não veem o pedido
// nem a resposta, só isto: o banco (para logs e métricas), o nome da operação e se repeti-la
// é seguro, que é tudo o que o Retry precisa para decidir.
type Operacao struct {
	Banco       string
	Nome        string // "saldo", "pagar", "consultar"
	Idempotente bool   // repetir é seguro?
}

// Politica é uma camada de resiliência. Executar recebe f, "o resto da pilha até o banco",
// e decide se chama f, quantas vezes e com qual contexto. Uma política que não chama f (o
// disjuntor aberto, o anteparo cheio) impede a chamada ao banco; uma que chama f várias vezes
// (o retry) gera várias chamadas. Passar funções como valor é o que deixa uma política
// envolver outra sem conhecê-la.
type Politica interface {
	Executar(ctx context.Context, op Operacao, f func(context.Context) error) error
}

// Decorado aplica uma política a todas as operações de um banco. Ele mesmo é um
// conector.Banco (tem os mesmos métodos), então pode embrulhar um adaptador ou outro
// Decorado, e quem está por cima não percebe a diferença: é o padrão Decorator.
type Decorado struct {
	interno  conector.Banco
	politica Politica
}

// Decorar embrulha o banco b com a política p (que pode ser uma Pilha de várias).
func Decorar(b conector.Banco, p Politica) *Decorado { return &Decorado{interno: b, politica: p} }

// Nome repassa o nome do banco embrulhado.
func (d *Decorado) Nome() string { return d.interno.Nome() }

// PagamentoIdempotente repassa a resposta do banco embrulhado: decorar não muda o contrato.
func (d *Decorado) PagamentoIdempotente() bool { return d.interno.PagamentoIdempotente() }

// LerSaldo passa a leitura pela política. Leitura é sempre idempotente (true).
func (d *Decorado) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	// A função anônima abaixo é uma closure: ela enxerga e escreve em s, declarada aqui fora.
	// A política só vê um error; o valor lido "escapa" por s. Se a política chamar a função
	// três vezes, s fica com o resultado da última.
	var s conector.Saldo
	err := d.politica.Executar(ctx, Operacao{d.Nome(), "saldo", true}, func(ctx context.Context) error {
		var err error
		s, err = d.interno.LerSaldo(ctx, conta)
		return err
	})
	return s, err
}

// Pagar passa o pagamento pela política, marcando a operação como idempotente só se o banco for.
func (d *Decorado) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	var r conector.Recibo
	err := d.politica.Executar(ctx, Operacao{d.Nome(), "pagar", d.PagamentoIdempotente()}, func(ctx context.Context) error {
		var err error
		r, err = d.interno.Pagar(ctx, p)
		return err
	})
	return r, err
}

// ErrNaoConsultavel indica que o banco não oferece consulta por referência.
var ErrNaoConsultavel = errors.New("banco não permite consultar pagamento por referência")

// ConsultarPagamento faz o Decorado implementar conector.Consultavel também, para que a
// consulta do ResolverAmbiguidade passe pelas mesmas proteções (disjuntor, anteparo, timeout)
// que o pagamento. Se o banco de baixo não sabe consultar, devolve ErrNaoConsultavel.
func (d *Decorado) ConsultarPagamento(ctx context.Context, ref string) (conector.Recibo, bool, error) {
	// Asserção de tipo com "ok": pergunta em tempo de execução se o banco embrulhado também
	// implementa Consultavel, sem entrar em pânico quando não implementa.
	c, ok := d.interno.(conector.Consultavel)
	if !ok {
		return conector.Recibo{}, false, ErrNaoConsultavel
	}
	var r conector.Recibo
	var achou bool
	err := d.politica.Executar(ctx, Operacao{d.Nome(), "consultar", true}, func(ctx context.Context) error {
		var err error
		r, achou, err = c.ConsultarPagamento(ctx, ref)
		return err
	})
	return r, achou, err
}

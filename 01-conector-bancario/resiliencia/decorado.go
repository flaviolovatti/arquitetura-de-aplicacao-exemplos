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
package resiliencia

import (
	"context"
	"errors"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// Operacao descreve a chamada que a política está protegendo.
type Operacao struct {
	Banco       string
	Nome        string // "saldo", "pagar", "consultar"
	Idempotente bool   // repetir é seguro?
}

// Politica é uma camada de resiliência.
type Politica interface {
	Executar(ctx context.Context, op Operacao, f func(context.Context) error) error
}

// Decorado aplica uma política a todas as operações de um banco.
type Decorado struct {
	interno  conector.Banco
	politica Politica
}

func Decorar(b conector.Banco, p Politica) *Decorado { return &Decorado{interno: b, politica: p} }

func (d *Decorado) Nome() string               { return d.interno.Nome() }
func (d *Decorado) PagamentoIdempotente() bool { return d.interno.PagamentoIdempotente() }

func (d *Decorado) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	var s conector.Saldo
	err := d.politica.Executar(ctx, Operacao{d.Nome(), "saldo", true}, func(ctx context.Context) error {
		var err error
		s, err = d.interno.LerSaldo(ctx, conta)
		return err
	})
	return s, err
}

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

func (d *Decorado) ConsultarPagamento(ctx context.Context, ref string) (conector.Recibo, bool, error) {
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

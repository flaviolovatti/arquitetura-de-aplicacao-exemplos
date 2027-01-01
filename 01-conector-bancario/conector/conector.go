// Package conector define a linguagem interna do conector bancário: o que é um saldo, um
// pagamento e uma falha, independente de qual banco está do outro lado.
//
// É a "porta" do Ports & Adapters. Os adaptadores (pacote adaptadores) traduzem cada banco
// para estes tipos, e os decoradores de resiliência (pacote resiliencia) embrulham qualquer
// Banco sem saber qual é. Nada aqui importa net/http: o domínio não conhece o transporte.
package conector

import (
	"context"
	"errors"
	"fmt"
	"time"
)

// Saldo é o que o conector entrega depois de ler a conta. DisponivelCentavos é o saldo que
// pode ser gasto agora (não o contábil), e LidoEm diz quão fresco o dado é: a Risk Engine
// usa isso para decidir se confia no número ou pede uma leitura nova.
type Saldo struct {
	Banco              string    `json:"banco"`
	Conta              string    `json:"conta"`
	DisponivelCentavos int64     `json:"disponivel_centavos"`
	LidoEm             time.Time `json:"lido_em"`
}

// PedidoDePagamento é o pedido já validado. Referencia é o EndToEndId: único por pagamento,
// gerado por quem pede, e o fio que liga este pedido ao extrato do banco no fim do dia.
type PedidoDePagamento struct {
	Banco      string `json:"banco"`
	Conta      string `json:"conta"`
	Centavos   int64  `json:"centavos"`
	Destino    string `json:"destino"`
	Referencia string `json:"referencia"`
}

// Recibo é a resposta do banco, traduzida.
type Recibo struct {
	Banco     string `json:"banco"`
	IDNoBanco string `json:"id_no_banco"`
	Status    string `json:"status"`
}

// <regiao porta-banco>

// Banco é a porta que todo adaptador implementa e que todo decorador de resiliência embrulha.
type Banco interface {
	Nome() string
	LerSaldo(ctx context.Context, conta string) (Saldo, error)
	Pagar(ctx context.Context, p PedidoDePagamento) (Recibo, error)
	// PagamentoIdempotente diz se repetir Pagar com a mesma Referencia é seguro.
	// O retry só repete um pagamento quando isto é verdade.
	PagamentoIdempotente() bool
}

// Consultavel é implementado pelos bancos que permitem descobrir se um pagamento existe
// a partir da referência. É a saída para o caso ambíguo num banco sem idempotência.
type Consultavel interface {
	ConsultarPagamento(ctx context.Context, referencia string) (Recibo, bool, error)
}

// </regiao porta-banco>

// <regiao tipos-de-falha>

// TipoDeFalha classifica um erro pelo que o chamador pode fazer com ele. Esta classificação
// é a decisão mais importante de um cliente resiliente: o retry, o circuit breaker e a API
// HTTP do conector decidem tudo a partir dela.
type TipoDeFalha int

const (
	// Transitoria: o banco não fez nada e pode dar certo se tentar de novo (503, 429, conexão recusada).
	Transitoria TipoDeFalha = iota + 1
	// Definitiva: tentar de novo dá o mesmo resultado (saldo insuficiente, conta inexistente, 400).
	Definitiva
	// Ambigua: não se sabe se o banco executou (timeout depois de enviar um POST).
	// Repetir pode pagar duas vezes; desistir pode deixar um pagamento feito sem registro.
	Ambigua
)

func (t TipoDeFalha) String() string {
	switch t {
	case Transitoria:
		return "transitória"
	case Definitiva:
		return "definitiva"
	case Ambigua:
		return "ambígua"
	}
	return "desconhecida"
}

// Falha é o erro que sai dos adaptadores. RetryAfter vem do banco (cabeçalho Retry-After)
// e, quando existe, manda mais que o backoff calculado.
type Falha struct {
	Tipo       TipoDeFalha
	Banco      string
	Motivo     string
	RetryAfter time.Duration
	Causa      error
}

func (f *Falha) Error() string {
	if f.Causa != nil {
		return fmt.Sprintf("%s: falha %s: %s: %v", f.Banco, f.Tipo, f.Motivo, f.Causa)
	}
	return fmt.Sprintf("%s: falha %s: %s", f.Banco, f.Tipo, f.Motivo)
}

func (f *Falha) Unwrap() error { return f.Causa }

// </regiao tipos-de-falha>

// Tipo extrai a classificação de qualquer erro. Erros que não são Falha (bugs, pânico
// convertido em erro) contam como definitivos: não se faz retry do desconhecido.
func Tipo(err error) TipoDeFalha {
	var f *Falha
	if errors.As(err, &f) {
		return f.Tipo
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return Transitoria
	}
	return Definitiva
}

// Erros de proteção. São transitórios do ponto de vista de quem chama (pode tentar mais
// tarde), mas o retry interno não insiste neles: o objetivo deles é justamente aliviar o banco.
var (
	ErrCircuitoAberto = errors.New("circuito aberto: o banco está falhando demais, chamada recusada sem tentar")
	ErrAnteparoCheio  = errors.New("anteparo cheio: chamadas demais em andamento para este banco")
)

// Package conector define a linguagem interna do conector bancário: o que é um saldo, um
// pagamento e uma falha, independente de qual banco está do outro lado.
//
// É a "porta" do Ports & Adapters (arquitetura hexagonal): o núcleo declara uma interface
// com o que precisa, e quem está do lado de fora se encaixa nela. Os adaptadores (pacote
// adaptadores) traduzem cada banco para estes tipos, os decoradores de resiliência (pacote
// resiliencia) embrulham qualquer Banco sem saber qual é, e a API HTTP (pacote api) só
// conversa com a interface. Nada aqui importa net/http: o domínio não conhece o transporte.
//
// Este arquivo tem os tipos de dados, a porta Banco e a classificação de falhas; trace.go
// tem a propagação do identificador de rastreamento (traceparent).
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

// Recibo é a resposta do banco, traduzida. IDNoBanco é o identificador que o banco deu ao
// pagamento (cada um tem o seu formato: "aur-00017", "bor-00017", um protocolo do Cerrado).
// Status costuma ser "RECEBIDO": o banco aceitou o pedido, mas o dinheiro ainda não mudou de
// conta. A liquidação (o dinheiro efetivamente movido) chega depois, por webhook (exemplo 06).
//
// As etiquetas `json:"..."` dizem ao encoding/json o nome de cada campo no JSON.
type Recibo struct {
	Banco     string `json:"banco"`
	IDNoBanco string `json:"id_no_banco"`
	Status    string `json:"status"`
}

// <regiao porta-banco>

// Banco é a porta que todo adaptador implementa e que todo decorador de resiliência embrulha.
// Em Go, uma interface é satisfeita implicitamente: qualquer tipo com estes métodos é um
// Banco, sem precisar declarar "implements". É isso que deixa um decorador (que também tem
// estes métodos) ficar no lugar do adaptador sem que a API perceba.
//
// O primeiro parâmetro, context.Context, carrega o prazo e o cancelamento de quem chamou (e
// o traceparent) até a chamada HTTP ao banco. Quando o prazo acaba, a chamada é abortada.
type Banco interface {
	// Nome é a chave do banco ("aurora", "borealis", "cerrado"), usada em rotas, logs e métricas.
	Nome() string
	// LerSaldo devolve o saldo disponível da conta. É uma leitura: repetir é sempre seguro.
	LerSaldo(ctx context.Context, conta string) (Saldo, error)
	// Pagar pede ao banco que debite a conta. É uma escrita: repetir pode pagar duas vezes,
	// a menos que o banco seja idempotente (veja PagamentoIdempotente).
	Pagar(ctx context.Context, p PedidoDePagamento) (Recibo, error)
	// PagamentoIdempotente diz se repetir Pagar com a mesma Referencia é seguro.
	// O retry só repete um pagamento quando isto é verdade.
	PagamentoIdempotente() bool
}

// Consultavel é implementado pelos bancos que permitem descobrir se um pagamento existe
// a partir da referência. É a saída para o caso ambíguo num banco sem idempotência.
// Devolve o recibo, se achou (true) ou não (false), e um erro se nem a consulta funcionou.
// É uma porta separada porque só o Borealis a implementa: quem precisa dela pergunta com uma
// asserção de tipo (b.(Consultavel)), em vez de obrigar todos os bancos a fingir que têm.
type Consultavel interface {
	ConsultarPagamento(ctx context.Context, referencia string) (Recibo, bool, error)
}

// </regiao porta-banco>

// <regiao tipos-de-falha>

// TipoDeFalha classifica um erro pelo que o chamador pode fazer com ele. Esta classificação
// é a decisão mais importante de um cliente resiliente: o retry, o circuit breaker e a API
// HTTP do conector decidem tudo a partir dela.
type TipoDeFalha int

// iota é um contador que o Go incrementa a cada constante do bloco. O "+ 1" faz o valor zero
// (o de um TipoDeFalha não inicializado) não significar nenhum tipo válido.
const (
	// Transitoria: o banco não fez nada e pode dar certo se tentar de novo (503, 429, conexão recusada).
	Transitoria TipoDeFalha = iota + 1
	// Definitiva: tentar de novo dá o mesmo resultado (saldo insuficiente, conta inexistente, 400).
	Definitiva
	// Ambigua: não se sabe se o banco executou (timeout depois de enviar um POST).
	// Repetir pode pagar duas vezes; desistir pode deixar um pagamento feito sem registro.
	Ambigua
)

// String dá o nome legível. Em Go, um tipo com método String() é impresso por ele em fmt e
// nos logs (interface fmt.Stringer).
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
// e, quando existe, manda mais que o backoff calculado. Motivo é o texto para humanos (logs,
// Problem Details); Causa guarda o erro original (de rede, de JSON) para não perder detalhe.
//
// Em Go, qualquer tipo com o método Error() string é um error. Por isso *Falha pode ser
// devolvida onde a assinatura diz error, e recuperada depois com errors.As.
type Falha struct {
	Tipo       TipoDeFalha
	Banco      string
	Motivo     string
	RetryAfter time.Duration
	Causa      error
}

// Error monta a mensagem, por exemplo "borealis: falha ambígua: pedido enviado e sem resposta: ...".
func (f *Falha) Error() string {
	if f.Causa != nil {
		return fmt.Sprintf("%s: falha %s: %s: %v", f.Banco, f.Tipo, f.Motivo, f.Causa)
	}
	return fmt.Sprintf("%s: falha %s: %s", f.Banco, f.Tipo, f.Motivo)
}

// Unwrap expõe a causa para errors.Is e errors.As, que percorrem a cadeia de erros
// embrulhados. Assim, errors.Is(err, context.DeadlineExceeded) enxerga o timeout lá dentro.
func (f *Falha) Unwrap() error { return f.Causa }

// </regiao tipos-de-falha>

// Tipo extrai a classificação de qualquer erro. Erros que não são Falha (bugs, pânico
// convertido em erro) contam como definitivos: não se faz retry do desconhecido.
//
// errors.As procura, na cadeia de erros, o primeiro que seja *Falha. A ordem importa: se uma
// Falha transitória embrulha uma ambígua (o que o ResolverAmbiguidade faz quando confirma que
// o banco não recebeu), vale a de fora, que é a mais recente e mais bem informada.
func Tipo(err error) TipoDeFalha {
	var f *Falha
	if errors.As(err, &f) {
		return f.Tipo
	}
	// Prazo esgotado sem Falha em volta: o prazo acabou antes de a requisição sair (por
	// exemplo, esperando um retry), então o banco não viu nada e tentar mais tarde é seguro.
	if errors.Is(err, context.DeadlineExceeded) {
		return Transitoria
	}
	return Definitiva
}

// Erros de proteção. São transitórios do ponto de vista de quem chama (pode tentar mais
// tarde), mas o retry interno não insiste neles: o objetivo deles é justamente aliviar o banco.
// São valores fixos (sentinelas), comparados com errors.Is, e não *Falha: por isso Tipo os
// classifica como definitivos, e quem se importa (retry, disjuntor, API) os testa antes.
var (
	ErrCircuitoAberto = errors.New("circuito aberto: o banco está falhando demais, chamada recusada sem tentar")
	ErrAnteparoCheio  = errors.New("anteparo cheio: chamadas demais em andamento para este banco")
)

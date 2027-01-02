// bancos.go: os três adaptadores, um por banco simulado (00-bancos-simulados). Cada seção
// mostra um jeito diferente de um banco ser "difícil": a Aurora é moderna e idempotente, o
// Borealis tem dois saldos e nenhuma idempotência (e por isso oferece ConsultarPagamento), e o
// Cerrado é legado e responde HTTP 200 até para erro. Todos usam base (comum.go) para a
// chamada HTTP e devolvem os tipos e as falhas de conector/conector.go.

package adaptadores

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// ================================================================ Aurora
// API moderna: centavos inteiros, códigos HTTP corretos e Idempotency-Key.

// Aurora é o adaptador do banco Aurora.
type Aurora struct{ base }

// NovoAurora cria o adaptador; url é a raiz do simulador (as rotas da Aurora ficam em /aurora/).
func NovoAurora(url string, c *http.Client) *Aurora {
	return &Aurora{base{nome: "aurora", url: url, cliente: c}}
}

// Nome devolve "aurora".
func (a *Aurora) Nome() string { return a.nome }

// PagamentoIdempotente é verdadeiro: a Aurora aceita Idempotency-Key e, ao receber a mesma
// chave de novo, devolve o pagamento já criado em vez de criar outro.
func (a *Aurora) PagamentoIdempotente() bool { return true }

// LerSaldo lê o saldo em centavos inteiros, que é o formato interno: nada a converter.
func (a *Aurora) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	// Struct anônima: o formato da resposta só existe aqui dentro, e é assim que ele não vaza.
	var r struct {
		SaldoCentavos int64     `json:"saldo_centavos"`
		AtualizadoEm  time.Time `json:"atualizado_em"`
	}
	status, cab, err := a.chamar(ctx, http.MethodGet, "/aurora/v1/contas/"+url.PathEscape(conta)+"/saldo", nil, nil, &r)
	if err != nil {
		return conector.Saldo{}, err
	}
	if status != http.StatusOK {
		return conector.Saldo{}, a.falhaPorStatus(status, cab, "saldo")
	}
	return conector.Saldo{Banco: a.nome, Conta: conta, DisponivelCentavos: r.SaldoCentavos, LidoEm: r.AtualizadoEm}, nil
}

// Pagar cria o pagamento com a referência como Idempotency-Key. 201 é "criado agora", 200 é
// "já existia com esta chave" (uma repetição): os dois são sucesso para nós.
func (a *Aurora) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	var r struct {
		ID     string `json:"id"`
		Status string `json:"status"`
		Erro   string `json:"erro"`
	}
	corpo := map[string]any{"conta_origem": p.Conta, "valor_centavos": p.Centavos, "destino": p.Destino, "referencia": p.Referencia}
	// A referência do pagamento É a chave de idempotência. Assim, qualquer repetição do mesmo
	// pagamento, venha de onde vier (retry, usuário clicando duas vezes), cai no mesmo registro.
	cab := map[string]string{"Idempotency-Key": p.Referencia}
	status, h, err := a.chamar(ctx, http.MethodPost, "/aurora/v1/pagamentos", cab, corpo, &r)
	if err != nil {
		return conector.Recibo{}, err
	}
	switch status {
	case http.StatusCreated, http.StatusOK:
		return conector.Recibo{Banco: a.nome, IDNoBanco: r.ID, Status: r.Status}, nil
	case http.StatusUnprocessableEntity:
		// 422: o banco entendeu o pedido e recusou (saldo insuficiente, conta inexistente).
		return conector.Recibo{}, &conector.Falha{Tipo: conector.Definitiva, Banco: a.nome, Motivo: r.Erro}
	default:
		return conector.Recibo{}, a.falhaPorStatus(status, h, r.Erro)
	}
}

// ================================================================ Borealis
// Valores em texto com ponto, dois saldos diferentes e NENHUMA idempotência.

// Borealis é o adaptador do banco Borealis. Além de conector.Banco, implementa
// conector.Consultavel: é o único que permite procurar um pagamento pela referência.
type Borealis struct{ base }

// NovoBorealis cria o adaptador; as rotas do Borealis ficam em /borealis/ no simulador.
func NovoBorealis(url string, c *http.Client) *Borealis {
	return &Borealis{base{nome: "borealis", url: url, cliente: c}}
}

// Nome devolve "borealis".
func (b *Borealis) Nome() string { return b.nome }

// PagamentoIdempotente é falso: o Borealis cria um pagamento novo a cada POST, mesmo com a
// mesma endToEndId. É esta resposta que faz o Retry não repetir um POST ambíguo e o
// ResolverAmbiguidade entrar em ação.
func (b *Borealis) PagamentoIdempotente() bool { return false }

// LerSaldo lê a lista de saldos e devolve o disponível, convertido de "500.00" para centavos.
// O Borealis informa dois: "booked" (contábil: o que já foi lançado) e "available"
// (disponível: o contábil menos bloqueios e pagamentos em andamento). Só o segundo pode ser gasto.
func (b *Borealis) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	var r struct {
		Balances []struct {
			Type   string `json:"type"`
			Amount string `json:"amount"`
		} `json:"balances"`
		AsOf time.Time `json:"asOf"`
	}
	status, cab, err := b.chamar(ctx, http.MethodGet, "/borealis/api/accounts/"+url.PathEscape(conta)+"/balances", nil, nil, &r)
	if err != nil {
		return conector.Saldo{}, err
	}
	if status != http.StatusOK {
		return conector.Saldo{}, b.falhaPorStatus(status, cab, "balances")
	}
	// Procura o saldo "available". Usar o primeiro da lista (que é o "booked") é o tipo de
	// bug que passa em todos os testes com dados bonitos e aparece em produção.
	for _, bal := range r.Balances {
		if bal.Type == "available" {
			c, err := centavos(bal.Amount, '.')
			// Valor que não se converte é definitivo: repetir traria o mesmo texto.
			if err != nil {
				return conector.Saldo{}, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "valor ilegível", Causa: err}
			}
			return conector.Saldo{Banco: b.nome, Conta: conta, DisponivelCentavos: c, LidoEm: r.AsOf}, nil
		}
	}
	return conector.Saldo{}, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "resposta sem saldo disponível"}
}

// Pagar cria o pagamento. O valor vai em texto ("15.00") e a referência no campo endToEndId,
// que o Borealis guarda e deixa consultar depois (mas não usa para deduplicar).
func (b *Borealis) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	var r struct {
		PaymentID string `json:"paymentId"`
		State     string `json:"state"`
	}
	corpo := map[string]string{"debtorAccount": p.Conta, "amount": texto(p.Centavos, "."), "creditor": p.Destino, "endToEndId": p.Referencia}
	status, cab, err := b.chamar(ctx, http.MethodPost, "/borealis/api/payments", nil, corpo, &r)
	if err != nil {
		return conector.Recibo{}, err
	}
	if status != http.StatusAccepted {
		return conector.Recibo{}, b.falhaPorStatus(status, cab, "payment")
	}
	// 202 quer dizer "recebi", não "paguei". O resultado final chega por webhook.
	return conector.Recibo{Banco: b.nome, IDNoBanco: r.PaymentID, Status: "RECEBIDO"}, nil
}

// ConsultarPagamento procura um pagamento pela referência. É a única forma de resolver um
// timeout num banco sem idempotência: perguntar antes de repetir.
func (b *Borealis) ConsultarPagamento(ctx context.Context, referencia string) (conector.Recibo, bool, error) {
	var r []struct {
		PaymentID string `json:"paymentId"`
		State     string `json:"state"`
	}
	status, cab, err := b.chamar(ctx, http.MethodGet, "/borealis/api/payments?endToEndId="+url.QueryEscape(referencia), nil, nil, &r)
	if err != nil {
		return conector.Recibo{}, false, err
	}
	if status != http.StatusOK {
		return conector.Recibo{}, false, b.falhaPorStatus(status, cab, "consulta")
	}
	// Lista vazia é uma resposta válida e valiosa: "não recebi". É ela que torna seguro repetir.
	if len(r) == 0 {
		return conector.Recibo{}, false, nil
	}
	return conector.Recibo{Banco: b.nome, IDNoBanco: r[0].PaymentID, Status: r[0].State}, true, nil
}

// ================================================================ Cerrado
// Legado: HTTP 200 para tudo, erro num código do corpo, vírgula decimal e deduplicação por NSU.

// Cerrado é o adaptador do banco legado Cerrado.
type Cerrado struct{ base }

// NovoCerrado cria o adaptador; as rotas do Cerrado ficam em /cerrado/ no simulador.
func NovoCerrado(url string, c *http.Client) *Cerrado {
	return &Cerrado{base{nome: "cerrado", url: url, cliente: c}}
}

// Nome devolve "cerrado".
func (c *Cerrado) Nome() string { return c.nome }

// PagamentoIdempotente é verdadeiro porque o Cerrado deduplica pelo NSU, e nós mandamos a
// referência como NSU. A idempotência não é do banco nem nossa: é do contrato entre os dois.
// NSU (número sequencial único) é o identificador que sistemas bancários legados usam para
// reconhecer uma transação repetida: o mesmo NSU duas vezes volta com o código 94, e a
// consulta por NSU diz como o pedido original terminou (veja Pagar).
func (c *Cerrado) PagamentoIdempotente() bool { return true }

// respostaCerrado é o envelope único do Cerrado: toda rota devolve estes campos, e o que
// importa é Codigo ("00" = sucesso). Saldo vem com vírgula decimal ("750,00").
type respostaCerrado struct {
	Codigo    string `json:"codigo"`
	Mensagem  string `json:"mensagem"`
	Saldo     string `json:"saldo"`
	Protocolo string `json:"protocolo"`
	// Só na consulta por NSU: a resposta que o pedido original recebeu.
	CodigoOriginal   string `json:"codigo_original"`
	MensagemOriginal string `json:"mensagem_original"`
}

// <regiao cerrado-codigos>

// falhaCerrado traduz a tabela de códigos do banco legado. O HTTP 200 não quer dizer nada
// aqui: quem decide se deu certo é o campo "codigo".
func (c *Cerrado) falhaCerrado(r respostaCerrado) error {
	switch r.Codigo {
	case "00":
		return nil
	case "94":
		// NSU duplicado: o pedido já tinha chegado, mas o 94 não diz se foi aprovado ou
		// recusado. Sozinho, é um resultado desconhecido (ambíguo), nunca um sucesso; Pagar
		// troca isto pelo desfecho real, consultando o NSU.
		return &conector.Falha{Tipo: conector.Ambigua, Banco: c.nome, Motivo: "NSU já recebido, desfecho desconhecido"}
	case "97": // excesso de requisições: o equivalente legado do HTTP 429
		return &conector.Falha{Tipo: conector.Transitoria, Banco: c.nome, Motivo: r.Mensagem, RetryAfter: time.Second}
	case "99": // sistema indisponível
		return &conector.Falha{Tipo: conector.Transitoria, Banco: c.nome, Motivo: r.Mensagem}
	default: // 51 saldo insuficiente/conta inexistente, 30 formato inválido...
		return &conector.Falha{Tipo: conector.Definitiva, Banco: c.nome, Motivo: fmt.Sprintf("código %s: %s", r.Codigo, r.Mensagem)}
	}
}

// </regiao cerrado-codigos>

// LerSaldo lê o saldo. Checa duas coisas, nesta ordem: o status HTTP (um proxy na frente do
// Cerrado ainda pode devolver 429 ou 5xx) e depois o código do corpo.
func (c *Cerrado) LerSaldo(ctx context.Context, conta string) (conector.Saldo, error) {
	var r respostaCerrado
	status, cab, err := c.chamar(ctx, http.MethodGet, "/cerrado/saldo?conta="+url.QueryEscape(conta), nil, nil, &r)
	if err != nil {
		return conector.Saldo{}, err
	}
	if status != http.StatusOK {
		return conector.Saldo{}, c.falhaPorStatus(status, cab, "saldo")
	}
	if err := c.falhaCerrado(r); err != nil {
		return conector.Saldo{}, err
	}
	v, err := centavos(r.Saldo, ',')
	if err != nil {
		return conector.Saldo{}, &conector.Falha{Tipo: conector.Definitiva, Banco: c.nome, Motivo: "saldo ilegível", Causa: err}
	}
	// O Cerrado não diz quando o saldo foi apurado; usamos a hora da leitura.
	return conector.Saldo{Banco: c.nome, Conta: conta, DisponivelCentavos: v, LidoEm: time.Now().UTC()}, nil
}

// Pagar faz a transferência mandando a referência como NSU. Se for uma repetição, o Cerrado
// responde 94 com o protocolo original; o 94 diz que o pedido "chegou", não que "pagou" (o
// original pode ter sido recusado por saldo). Por isso Pagar consulta o NSU e devolve o
// desfecho do original: o recibo se foi aprovado, a mesma recusa se foi recusado.
func (c *Cerrado) Pagar(ctx context.Context, p conector.PedidoDePagamento) (conector.Recibo, error) {
	var r respostaCerrado
	corpo := map[string]string{"conta": p.Conta, "valor": texto(p.Centavos, ","), "favorecido": p.Destino, "nsu": p.Referencia}
	status, cab, err := c.chamar(ctx, http.MethodPost, "/cerrado/transferencia", nil, corpo, &r)
	if err != nil {
		return conector.Recibo{}, err
	}
	if status != http.StatusOK {
		return conector.Recibo{}, c.falhaPorStatus(status, cab, "transferencia")
	}
	if r.Codigo == "94" {
		return c.desfechoDoOriginal(ctx, p.Referencia)
	}
	if err := c.falhaCerrado(r); err != nil {
		return conector.Recibo{}, err
	}
	return conector.Recibo{Banco: c.nome, IDNoBanco: r.Protocolo, Status: "RECEBIDO"}, nil
}

// <regiao cerrado-94>

// desfechoDoOriginal resolve um 94 perguntando ao Cerrado como terminou o pedido com este
// NSU (GET /cerrado/consulta). Aprovado (00) vira o recibo; recusado (51...) vira a mesma
// falha definitiva que o original teria recebido. Se nem a consulta responder com clareza
// (rede, 97, 99, NSU não encontrado), o resultado fica ambíguo: é o caminho que já existe
// para "não sei se pagou" (o retry repete, porque o Cerrado deduplica, e se ainda assim não
// souber a API responde 504 resultado-desconhecido). O que não pode acontecer é presumir sucesso.
func (c *Cerrado) desfechoDoOriginal(ctx context.Context, nsu string) (conector.Recibo, error) {
	ambigua := func(motivo string, causa error) (conector.Recibo, error) {
		return conector.Recibo{}, &conector.Falha{Tipo: conector.Ambigua, Banco: c.nome,
			Motivo: "NSU já recebido e " + motivo, Causa: causa}
	}
	var r respostaCerrado
	status, _, err := c.chamar(ctx, http.MethodGet, "/cerrado/consulta?nsu="+url.QueryEscape(nsu), nil, nil, &r)
	if err != nil {
		return ambigua("a consulta falhou", err)
	}
	if status != http.StatusOK || r.Codigo != "00" {
		return ambigua(fmt.Sprintf("a consulta não respondeu (HTTP %d, código %s)", status, r.Codigo), nil)
	}
	switch r.CodigoOriginal {
	case "00":
		return conector.Recibo{Banco: c.nome, IDNoBanco: r.Protocolo, Status: "RECEBIDO"}, nil
	case "", "94", "97", "99":
		// Sem desfecho (ou um código que não é desfecho de pagamento): não dá para saber.
		return ambigua("a consulta não trouxe o desfecho", nil)
	default:
		return conector.Recibo{}, c.falhaCerrado(respostaCerrado{Codigo: r.CodigoOriginal, Mensagem: r.MensagemOriginal})
	}
}

// </regiao cerrado-94>

// ================================================================ dinheiro em texto

// centavos converte dinheiro em texto ("1234,56" ou "1234.56") para centavos inteiros. Dinheiro
// nunca passa por float64 aqui: 0,1 + 0,2 em ponto flutuante não dá exatamente 0,3, e em
// milhões de lançamentos esses restos viram diferenças na reconciliação.
//
// Aceita até duas casas ("12" vira 1200, "12,5" vira 1250) e recusa mais ("12,345"). Valores
// negativos são tratados à parte porque "-0,50" tem parte inteira "-0", que vale 0.
func centavos(s string, sep byte) (int64, error) {
	inteiro, frac, _ := strings.Cut(strings.TrimSpace(s), string(sep))
	if len(frac) > 2 {
		return 0, fmt.Errorf("mais de duas casas: %q", s)
	}
	frac = (frac + "00")[:2] // completa à direita: "5" vira "50" (meio real), não "05"
	i, err := strconv.ParseInt(inteiro, 10, 64)
	if err != nil {
		return 0, err
	}
	f, _ := strconv.ParseInt(frac, 10, 64)
	if i < 0 || strings.HasPrefix(inteiro, "-") {
		return i*100 - f, nil
	}
	return i*100 + f, nil
}

// texto faz o caminho inverso: 1500 centavos viram "15,00" ou "15.00". %02d garante dois
// dígitos nos centavos (5 vira "05"). Só serve para valores positivos, que é o que Pagar manda.
func texto(c int64, sep string) string {
	return fmt.Sprintf("%d%s%02d", c/100, sep, c%100)
}

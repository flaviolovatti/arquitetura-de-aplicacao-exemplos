// Package adaptadores tem um adaptador por banco. Cada um é uma camada anticorrupção
// (Anti-Corruption Layer, do DDD): traduz o formato, os nomes, o jeito de representar
// dinheiro e, principalmente, o jeito de falhar de cada banco para a linguagem do conector.
//
// Regra da casa: nada do formato de um banco vaza para fora do seu trecho. Se amanhã o
// Cerrado mudar de "1234,56" para centavos, só a seção do Cerrado em bancos.go muda.
//
// Este arquivo (comum.go) tem o que os três adaptadores compartilham: a chamada HTTP, a
// classificação de falhas de rede e de status HTTP, e a função Todos, que monta os três.
// bancos.go tem um adaptador por banco. Os adaptadores implementam conector.Banco e são
// embrulhados pelos decoradores de resiliencia/ (cmd/conector e cmd/demo fazem a montagem).
package adaptadores

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// base guarda o que todo adaptador precisa: o nome do banco, a URL do simulador e o
// cliente HTTP compartilhado. Cada adaptador "embute" base (type Aurora struct{ base }):
// em Go isso é composição, e os métodos de base (chamar, falhaDeRede...) ficam disponíveis
// direto no adaptador, como a.chamar(...), sem herança.
//
// O cliente HTTP NÃO tem Timeout: o prazo de cada chamada vem do contexto, que o decorador
// de timeout controla. Um timeout fixo escondido aqui seria uma segunda regra de tempo,
// difícil de enxergar e de ajustar.
type base struct {
	nome    string
	url     string
	cliente *http.Client
}

// chamar faz a requisição e decodifica o JSON de resposta em saida (se não for nil).
// Devolve o status HTTP para o adaptador interpretar, ou uma Falha já classificada quando
// o problema foi de rede. any é o mesmo que interface{}: aceita qualquer valor.
//
// Ela NÃO interpreta o status: 4xx e 5xx voltam sem erro, porque cada banco dá um sentido
// diferente a eles (o Cerrado até responde 200 para erros). Quem decide é o adaptador.
func (b base) chamar(ctx context.Context, metodo, caminho string, cabecalhos map[string]string, corpo any, saida any) (int, http.Header, error) {
	var leitor io.Reader
	if corpo != nil {
		j, err := json.Marshal(corpo)
		if err != nil {
			return 0, nil, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "corpo inválido", Causa: err}
		}
		leitor = bytes.NewReader(j)
	}
	// WithContext amarra a requisição ao contexto: se o prazo acabar, o cliente HTTP aborta a
	// conexão e Do devolve erro. É assim que o decorador de timeout consegue interromper a chamada.
	req, err := http.NewRequestWithContext(ctx, metodo, b.url+caminho, leitor)
	if err != nil {
		return 0, nil, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "requisição inválida", Causa: err}
	}
	req.Header.Set("Content-Type", "application/json")
	// O banco recebe o mesmo trace-id, num span novo: se ele também registrar, os logs dos
	// dois lados se juntam numa busca.
	if tp := conector.TraceDe(ctx); tp != "" {
		req.Header.Set("traceparent", conector.FilhoDe(tp))
	}
	for k, v := range cabecalhos {
		req.Header.Set(k, v)
	}

	resp, err := b.cliente.Do(req)
	if err != nil {
		return 0, nil, b.falhaDeRede(metodo, err)
	}
	// defer adia o Close para a saída da função, por qualquer caminho. Sem fechar o corpo, a
	// conexão não volta ao pool e, sob carga, o processo fica sem conexões.
	defer resp.Body.Close()
	// 5xx costuma vir com corpo em HTML ou vazio: nem tenta decodificar. Em 4xx tenta (o corpo
	// pode ter a mensagem de erro), mas um corpo ilegível não é problema; só em 2xx ele é,
	// porque aí o "sucesso" sem dados legíveis não serve para nada. É transitório porque uma
	// resposta cortada no meio tende a vir inteira na próxima.
	if saida != nil && resp.StatusCode < 500 {
		if err := json.NewDecoder(resp.Body).Decode(saida); err != nil && resp.StatusCode < 300 {
			return resp.StatusCode, resp.Header, &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "resposta ilegível", Causa: err}
		}
	}
	return resp.StatusCode, resp.Header, nil
}

// <regiao falha-de-rede>

// falhaDeRede classifica um erro de transporte. A pergunta que importa é: a requisição
// chegou a sair? Se a conexão nem abriu (dial), o banco não viu nada e repetir é seguro.
// Se saiu e não voltou resposta, num GET tanto faz, mas num POST o resultado é ambíguo.
func (b base) falhaDeRede(metodo string, err error) error {
	var opErr *net.OpError
	// "dial" é a etapa de abrir a conexão TCP. Falhou ali (porta fechada, servidor fora), nenhum
	// byte do pedido saiu, então nem um POST pode ter sido executado.
	if errors.As(err, &opErr) && opErr.Op == "dial" {
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "conexão recusada", Causa: err}
	}
	if metodo == http.MethodGet {
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "sem resposta", Causa: err}
	}
	return &conector.Falha{Tipo: conector.Ambigua, Banco: b.nome, Motivo: "pedido enviado e sem resposta", Causa: err}
}

// </regiao falha-de-rede>

// falhaPorStatus traduz os códigos HTTP comuns para a classificação do conector:
//   - 429 (excesso de requisições) é transitória e traz o Retry-After do banco;
//   - 5xx (erro do servidor) é transitória: o banco respondeu que não processou;
//   - o resto (4xx) é definitiva: o pedido está errado e repetir dá o mesmo resultado.
//
// Atenção: tratar 5xx como "não executou" é uma suposição sobre o contrato do banco. Um banco
// que debitasse e depois devolvesse 500 exigiria tratar 5xx em POST como ambíguo.
func (b base) falhaPorStatus(status int, cab http.Header, motivo string) error {
	switch {
	case status == http.StatusTooManyRequests:
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "limite do banco", RetryAfter: lerRetryAfter(cab)}
	case status >= 500:
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: fmt.Sprintf("HTTP %d", status)}
	default:
		return &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: fmt.Sprintf("HTTP %d: %s", status, motivo)}
	}
}

// lerRetryAfter lê o cabeçalho Retry-After em segundos. O cabeçalho também pode vir como uma
// data HTTP; esse formato não é tratado aqui e cai no 0 (o retry usa o próprio backoff).
func lerRetryAfter(cab http.Header) time.Duration {
	if cab == nil {
		return 0
	}
	if s, err := strconv.Atoi(cab.Get("Retry-After")); err == nil {
		return time.Duration(s) * time.Second
	}
	return 0
}

// Todos monta os três adaptadores apontando para a URL do simulador. Todos compartilham o
// mesmo http.Client (e, portanto, o mesmo pool de conexões). Devolve a porta, não os tipos
// concretos: quem monta o conector não precisa saber qual é qual.
func Todos(urlBancos string, cliente *http.Client) []conector.Banco {
	return []conector.Banco{
		NovoAurora(urlBancos, cliente),
		NovoBorealis(urlBancos, cliente),
		NovoCerrado(urlBancos, cliente),
	}
}

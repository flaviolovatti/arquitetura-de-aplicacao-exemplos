// Package adaptadores tem um adaptador por banco. Cada um é uma camada anticorrupção
// (Anti-Corruption Layer, do DDD): traduz o formato, os nomes, o jeito de representar
// dinheiro e, principalmente, o jeito de falhar de cada banco para a linguagem do conector.
//
// Regra da casa: nada do formato de um banco vaza para fora do seu arquivo. Se amanhã o
// Cerrado mudar de "1234,56" para centavos, só cerrado.go muda.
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

// cliente HTTP compartilhado pelos adaptadores. Repare que NÃO tem Timeout: o prazo de cada
// chamada vem do contexto, que o decorador de timeout controla. Um timeout fixo escondido
// aqui seria uma segunda regra de tempo, difícil de enxergar e de ajustar.
type base struct {
	nome    string
	url     string
	cliente *http.Client
}

// chamar faz a requisição e decodifica o JSON de resposta em saida (se não for nil).
// Devolve o status HTTP para o adaptador interpretar, ou uma Falha já classificada quando
// o problema foi de rede.
func (b base) chamar(ctx context.Context, metodo, caminho string, cabecalhos map[string]string, corpo any, saida any) (int, http.Header, error) {
	var leitor io.Reader
	if corpo != nil {
		j, err := json.Marshal(corpo)
		if err != nil {
			return 0, nil, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "corpo inválido", Causa: err}
		}
		leitor = bytes.NewReader(j)
	}
	req, err := http.NewRequestWithContext(ctx, metodo, b.url+caminho, leitor)
	if err != nil {
		return 0, nil, &conector.Falha{Tipo: conector.Definitiva, Banco: b.nome, Motivo: "requisição inválida", Causa: err}
	}
	req.Header.Set("Content-Type", "application/json")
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
	defer resp.Body.Close()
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
	if errors.As(err, &opErr) && opErr.Op == "dial" {
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "conexão recusada", Causa: err}
	}
	if metodo == http.MethodGet {
		return &conector.Falha{Tipo: conector.Transitoria, Banco: b.nome, Motivo: "sem resposta", Causa: err}
	}
	return &conector.Falha{Tipo: conector.Ambigua, Banco: b.nome, Motivo: "pedido enviado e sem resposta", Causa: err}
}

// </regiao falha-de-rede>

// falhaPorStatus traduz os códigos HTTP comuns.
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

func lerRetryAfter(cab http.Header) time.Duration {
	if cab == nil {
		return 0
	}
	if s, err := strconv.Atoi(cab.Get("Retry-After")); err == nil {
		return time.Duration(s) * time.Second
	}
	return 0
}

// Todos monta os três adaptadores apontando para a URL do simulador.
func Todos(urlBancos string, cliente *http.Client) []conector.Banco {
	return []conector.Banco{
		NovoAurora(urlBancos, cliente),
		NovoBorealis(urlBancos, cliente),
		NovoCerrado(urlBancos, cliente),
	}
}

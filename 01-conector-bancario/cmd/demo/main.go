// Demo do conector bancário: roda quatro cenários de falha contra os bancos simulados, em
// cada um dos quatro degraus de resiliência, e imprime o que aconteceu.
//
//	go run ./01-conector-bancario/cmd/demo
//
// Tudo roda no mesmo processo (o simulador sobe num httptest.Server), então a demo não
// precisa de Docker nem de outros serviços no ar.
//
// Para cada par (cenário, degrau), sobe um simulador novo com o caos do cenário, monta o
// adaptador com resiliencia.Montar, dispara as chamadas em paralelo e, no fim, pergunta ao
// próprio simulador quantas requisições recebeu e quais pagamentos registrou. É assim que a
// coluna "duplicados" mede o dano real no banco, e não o que o conector acha que fez.
// A saída é copiada para docs/saidas/ e mostrada na página docs/01-conector-bancario.html.
package main

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/adaptadores"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/resiliencia"
)

// cenario descreve uma situação de falha: qual banco, que caos ligar nele, quantas chamadas
// fazer e com quanta concorrência, e o prazo total que cada chamador dá.
type cenario struct {
	titulo      string
	explicacao  string
	banco       string
	caos        simulador.Caos
	operacao    string // "saldo" ou "pagar"
	chamadas    int
	concorrente int           // quantas chamadas ficam em andamento ao mesmo tempo
	prazoTotal  time.Duration // o prazo de cada chamada, que o conector recebe no contexto
	limites     resiliencia.Limites
}

// resultado é uma linha da tabela da demo. desconhecidos são pagamentos que terminaram com
// falha ambígua; duplicados são pagamentos a mais que o simulador registrou com a mesma
// referência; requisicoes é o que o banco recebeu (inclui retries e consultas).
type resultado struct {
	ok, falhas, desconhecidos, duplicados, requisicoes int
	p99                                                time.Duration
	motivos                                            map[string]int
}

// main roda os quatro cenários nos quatro degraus e imprime uma tabela por cenário.
func main() {
	// Os números de caos foram escolhidos para cada degrau mostrar o seu defeito: 5% de
	// travamento (A) é raro o bastante para parecer "funciona", 15% de respostas perdidas (B)
	// gera duplicados visíveis em 100 pagamentos, 100% de erro (C) é o banco fora do ar, e a
	// rajada de 40 contra o limite de 10/s (D) mostra o 429 sem o banco estar doente.
	cenarios := []cenario{
		{
			titulo:     "A. Aurora trava 5% das requisições",
			explicacao: "Sem timeout, quem chama fica preso até desistir (prazo de 2 s).",
			banco:      simulador.Aurora, operacao: "saldo", chamadas: 200, concorrente: 20, prazoTotal: 2 * time.Second,
			caos:    simulador.Caos{LatenciaMs: 30, JitterMs: 20, TaxaTravamento: 0.05},
			limites: resiliencia.Limites{TimeoutPorTentativa: 300 * time.Millisecond, ChamadasSimultaneas: 20},
		},
		{
			titulo:     "B. Borealis executa o pagamento e perde a resposta (15%)",
			explicacao: "O Borealis não tem idempotência: repetir um POST sem resposta paga duas vezes.",
			banco:      simulador.Borealis, operacao: "pagar", chamadas: 100, concorrente: 10, prazoTotal: 3 * time.Second,
			caos:    simulador.Caos{LatenciaMs: 40, JitterMs: 20, TaxaRespostaPerdida: 0.15, TaxaErro: 0.05},
			limites: resiliencia.Limites{TimeoutPorTentativa: 400 * time.Millisecond, ChamadasSimultaneas: 10},
		},
		{
			titulo:     "C. Cerrado fora do ar (100% de erro)",
			explicacao: "Retry sem disjuntor multiplica o tráfego justamente no banco que está caído.",
			banco:      simulador.Cerrado, operacao: "saldo", chamadas: 300, concorrente: 20, prazoTotal: 2 * time.Second,
			caos:    simulador.Caos{LatenciaMs: 20, TaxaErro: 1},
			limites: resiliencia.Limites{TimeoutPorTentativa: 300 * time.Millisecond, ChamadasSimultaneas: 20},
		},
		{
			titulo:     "D. Rajada de 40 leituras no Cerrado, que aceita 10 por segundo",
			explicacao: "Esperar a vez do nosso lado custa menos do que tomar recusas e retries.",
			banco:      simulador.Cerrado, operacao: "saldo", chamadas: 40, concorrente: 40, prazoTotal: 5 * time.Second,
			caos:    simulador.Caos{LatenciaMs: 20, LimitePorSegundo: 10},
			limites: resiliencia.Limites{TimeoutPorTentativa: 500 * time.Millisecond, ChamadasSimultaneas: 40, RequisicoesPorSeg: 10},
		},
	}

	nomes := map[resiliencia.Degrau]string{1: "1 ingênuo", 2: "2 timeout+retry", 3: "3 +critério+disjuntor", 4: "4 +limitador"}
	for _, c := range cenarios {
		fmt.Printf("\n%s\n%s\n", c.titulo, c.explicacao)
		fmt.Printf("  %-22s %8s %8s %13s %11s %14s %9s\n", "degrau", "ok", "falhas", "desconhecido", "duplicados", "req. ao banco", "p99")
		for d := resiliencia.Degrau(1); d <= 4; d++ {
			r := rodar(c, d)
			fmt.Printf("  %-22s %8d %8d %13d %11d %14d %9s\n", nomes[d], r.ok, r.falhas, r.desconhecidos, r.duplicados, r.requisicoes, r.p99.Round(time.Millisecond))
			if len(r.motivos) > 0 {
				fmt.Printf("  %-22s principais motivos: %s\n", "", resumir(r.motivos))
			}
		}
	}
	fmt.Println("\nLeitura: 'desconhecido' = pagamento que pode ou não ter acontecido; 'duplicados' = pagamentos repetidos no banco.")
}

// rodar executa um cenário num degrau, com um simulador novo (para as contagens começarem do zero).
func rodar(c cenario, d resiliencia.Degrau) resultado {
	// Semente fixa: o sorteio do caos é o mesmo a cada execução. Os números ainda variam um
	// pouco porque a ordem em que as goroutines chegam ao banco muda.
	sim := simulador.Novo(simulador.Config{Caos: map[string]simulador.Caos{c.banco: c.caos}, Semente: 42})
	srv := httptest.NewServer(sim.Handler())
	// defer: fecha o servidor de teste quando rodar terminar, aconteça o que acontecer.
	defer srv.Close()

	silencioso := slog.New(slog.NewTextHandler(io.Discard, nil))
	metricas := resiliencia.NovasMetricas(nil)
	cliente := &http.Client{Transport: &http.Transport{MaxIdleConnsPerHost: 100}}
	var banco conector.Banco
	for _, b := range adaptadores.Todos(srv.URL, cliente) {
		if b.Nome() == c.banco {
			banco = resiliencia.Montar(b, d, c.limites, metricas, silencioso)
		}
	}

	// mu protege r, que todas as goroutines atualizam; wg espera todas terminarem; sem é um
	// semáforo (canal com buffer) que deixa no máximo c.concorrente chamadas ao mesmo tempo.
	var (
		mu  sync.Mutex
		r   = resultado{motivos: map[string]int{}}
		wg  sync.WaitGroup
		sem = make(chan struct{}, c.concorrente)
	)
	for i := range c.chamadas { // range sobre um inteiro (Go 1.22+): i vai de 0 a c.chamadas-1
		wg.Add(1)
		sem <- struct{}{} // bloqueia aqui quando já há c.concorrente em andamento
		go func(i int) {
			defer wg.Done()
			defer func() { <-sem }()
			ctx, cancelar := context.WithTimeout(context.Background(), c.prazoTotal)
			defer cancelar()
			var err error
			if c.operacao == "saldo" {
				_, err = banco.LerSaldo(ctx, contaDe(c.banco))
			} else {
				// Uma referência por pedido (e por degrau): se o simulador tiver duas com a mesma
				// referência, foi o conector que pagou duas vezes.
				_, err = banco.Pagar(ctx, conector.PedidoDePagamento{Banco: c.banco, Conta: contaDe(c.banco),
					Centavos: 100, Destino: "loja", Referencia: fmt.Sprintf("E2E-%d-%04d", d, i)})
			}
			mu.Lock()
			defer mu.Unlock()
			switch {
			case err == nil:
				r.ok++
			case conector.Tipo(err) == conector.Ambigua:
				r.desconhecidos++
			default:
				r.falhas++
				r.motivos[motivo(err)]++
			}
		}(i)
	}
	wg.Wait()

	// A verdade vem do banco, não do conector: quantas requisições chegaram e quantos
	// pagamentos existem por referência.
	r.requisicoes = sim.Requisicoes()[c.banco]
	r.p99 = metricas.Percentil(c.banco, c.operacao, 99)
	porReferencia := map[string]int{}
	for _, p := range sim.Pagamentos() {
		porReferencia[p.Referencia]++
	}
	for _, n := range porReferencia {
		if n > 1 {
			r.duplicados += n - 1
		}
	}
	return r
}

// contaDe devolve a conta usada em cada banco.
func contaDe(banco string) string {
	// Contas com saldo de sobra para a demo não esbarrar em "saldo insuficiente".
	return map[string]string{simulador.Aurora: "carla-003", simulador.Borealis: "diego-102", simulador.Cerrado: "eva-202"}[banco]
}

// motivo resume um erro numa categoria curta para a linha "principais motivos". Procura
// palavras na mensagem, o que só serve para uma demo: em código de produção, a categoria
// viria de um campo estruturado (como o Tipo da Falha), nunca do texto.
func motivo(err error) string {
	switch err {
	case conector.ErrCircuitoAberto:
		return "circuito aberto"
	case conector.ErrAnteparoCheio:
		return "anteparo cheio"
	}
	s := err.Error()
	switch {
	case strings.Contains(s, "timeout"), strings.Contains(s, "deadline"):
		return "timeout"
	case strings.Contains(s, "EXCESSO"), strings.Contains(s, "limite"):
		return "limite do banco"
	case strings.Contains(s, "INDISPONIVEL"), strings.Contains(s, "HTTP 5"):
		return "banco indisponível"
	}
	return "outro"
}

// resumir lista os motivos do mais frequente para o menos frequente: "timeout (9), outro (1)".
func resumir(m map[string]int) string {
	type par struct {
		k string
		v int
	}
	var ps []par
	for k, v := range m {
		ps = append(ps, par{k, v})
	}
	sort.Slice(ps, func(i, j int) bool { return ps[i].v > ps[j].v })
	var partes []string
	for _, p := range ps {
		partes = append(partes, fmt.Sprintf("%s (%d)", p.k, p.v))
	}
	return strings.Join(partes, ", ")
}

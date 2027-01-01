// Demo do receptor de webhooks: uma tempestade de avisos de status (duplicados, fora de
// ordem, forjados e reenviados de uma captura antiga) contra o receptor ingênuo e o robusto.
//
// Tudo roda num processo só: os avisos são gerados pelo simulador do exemplo 00
// (simulador.GerarEnvios) e mandados por HTTP de verdade a servidores httptest locais, um
// com receptor.NovoReceptorIngenuo e outro com receptor.Receptor. O "efeito" é uma função de
// mentira que conta chamadas, no lugar de DestinoAPI. A saída é a que aparece na página
// docs/06-receptor-de-webhooks.html (capturada em docs/saidas/).
//
//	go run ./06-receptor-de-webhooks/cmd/demo
package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/06-receptor-de-webhooks/receptor"
)

const segredo = "segredo-de-exemplo"

func main() {
	tempestade()
	backpressure()
}

// tempestade manda os mesmos 553 avisos embaralhados para os dois receptores e compara o
// status final de cada pagamento com a verdade (o que o banco decidiu).
func tempestade() {
	fmt.Println("\n1. Tempestade: 200 pagamentos, 30% de duplicatas, 40% fora de ordem, 10 eventos forjados e 5 replays")
	rnd := rand.New(rand.NewPCG(7, 7)) // semente fixa: os mesmos sorteios a cada execução
	agora := time.Now()
	verdade := map[string]string{} // pagamento -> status final decidido pelo banco
	var envios []simulador.Envio
	for i := range 200 {
		p := simulador.Pagamento{ID: fmt.Sprintf("aur-%05d", i), Banco: "aurora", Referencia: fmt.Sprintf("E2E%05d", i), Status: simulador.StatusLiquidado}
		if rnd.IntN(5) == 0 { // 1 em 5 rejeitados
			p.Status = simulador.StatusRejeitado
		}
		verdade[p.ID] = p.Status
		// Cada pagamento gera dois avisos (EM_PROCESSAMENTO v2 e o final v3), às vezes
		// invertidos (40%) e cada um às vezes duplicado (30%). O "..." espalha a lista no append.
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{TaxaDuplicado: 0.3, TaxaForaDeOrdem: 0.4}, rnd, agora)...)
	}
	// Um atacante tenta marcar como LIQUIDADO pagamentos que o banco rejeitou.
	// Ele não sabe o segredo, então assina com um chute; e troca a versão para 9, para
	// "ganhar" de qualquer aviso verdadeiro. São 10 pagamentos × 2 avisos = 20 forjados.
	forjados := 0
	for id, st := range verdade {
		if st == simulador.StatusRejeitado && forjados < 10 {
			p := simulador.Pagamento{ID: id, Banco: "aurora", Status: simulador.StatusLiquidado}
			for _, e := range simulador.GerarEnvios(p, "segredo-que-o-atacante-chutou", simulador.CaosWebhook{}, rnd, agora) {
				e.Corpo = bytes.Replace(e.Corpo, []byte(`"versao":3`), []byte(`"versao":9`), 1)
				envios = append(envios, e)
			}
			forjados++
		}
	}
	// Replays: eventos verdadeiros, capturados uma hora atrás, reenviados agora.
	// A assinatura é autêntica (segredo certo), mas o t tem uma hora: 5 × 2 = 10 avisos que só
	// a janela de tempo barra.
	for i := range 5 {
		p := simulador.Pagamento{ID: fmt.Sprintf("velho-%d", i), Banco: "aurora", Status: simulador.StatusLiquidado}
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{}, rnd, agora.Add(-time.Hour))...)
	}
	rnd.Shuffle(len(envios), func(i, j int) { envios[i], envios[j] = envios[j], envios[i] })
	fmt.Printf("   %d requisições HTTP no total\n", len(envios))

	// Efeito de cada evento: faz o papel de avisar a API de pagamentos e só conta as chamadas
	// (não filtra status intermediários como o DestinoAPI faz). Para um pagamento específico,
	// aur-00042, ela falha sempre até alguém corrigir: os avisos dele vão para a DLQ.
	// atomic.Int64/atomic.Bool porque vários trabalhadores chamam ao mesmo tempo.
	var efeitos atomic.Int64
	var corrigido atomic.Bool
	destino := func(_ context.Context, ev receptor.Evento) error {
		if ev.PagamentoID == "aur-00042" && !corrigido.Load() {
			return errors.New("API de pagamentos: pagamento travado por lock antigo")
		}
		efeitos.Add(1)
		return nil
	}

	// --- ingênuo: cada aviso dispara o efeito e sobrescreve o status, na ordem de chegada.
	ingenuo := receptor.NovoReceptorIngenuo(destino)
	enviarTodos(httptest.NewServer(ingenuo), envios)
	errados := 0
	for id, st := range verdade {
		if ingenuo.Status[id] != st {
			errados++
		}
	}
	fmt.Printf("   ingênuo: %d eventos processados (%d efeitos disparados), %d pagamentos com status final errado, %d alterados por forjados/replays\n",
		ingenuo.Processados, efeitos.Load(), errados, contarIntrusos(ingenuo.Status, verdade))

	// --- robusto: o mesmo tráfego, com assinatura, inbox, fila, versão e DLQ.
	efeitos.Store(0) // zera o contador para medir só o robusto
	estados := receptor.NovosEstados()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	proc := receptor.NovoProcessador(1000, 8, 3, estados, destino, log)
	rc := &receptor.Receptor{Segredos: []string{segredo}, Janela: 5 * time.Minute, Inbox: receptor.NovaInbox(), Processador: proc, Agora: time.Now, Log: log}
	enviarTodos(httptest.NewServer(rc.Handler()), envios)
	proc.Esperar() // o 202 só diz "aceito": espera os trabalhadores terminarem antes de contar
	c := &proc.Contadores
	errados = 0
	for id, st := range verdade {
		if estados.Status(id) != st {
			errados++
		}
	}
	fmt.Printf("   robusto: %d aceitos, %d duplicatas descartadas, %d obsoletos ignorados, %d recusados por assinatura/replay\n",
		c.Aceitos.Load(), c.Duplicados.Load(), c.Obsoletos.Load(), c.Invalidos.Load())
	fmt.Printf("            %d efeitos disparados, %d pagamentos com status errado, %d na DLQ: %q\n",
		efeitos.Load(), errados, len(proc.Mortas()), proc.Mortas()[0].Erro)
	// Alguém olhou a DLQ, corrigiu a causa (o "lock antigo") e manda reprocessar.
	corrigido.Store(true)
	fmt.Printf("   depois da correção, reprocessando a DLQ: %d reenfileirado(s)", proc.Reprocessar())
	proc.Esperar()
	errados = 0
	for id, st := range verdade {
		if estados.Status(id) != st {
			errados++
		}
	}
	fmt.Printf(" -> %d pagamentos com status errado\n", errados)
}

// backpressure manda 300 avisos de uma vez a um receptor com fila pequena e efeito lento.
// Os que recebem 503 são reenviados na rodada seguinte, como um banco faria; a demo mostra
// que, no fim, nada se perdeu.
func backpressure() {
	fmt.Println("\n2. Backpressure: 300 eventos de uma vez, fila de 50, 8 trabalhadores e efeito lento (10 ms)")
	rnd := rand.New(rand.NewPCG(1, 1))
	var envios []simulador.Envio
	for i := range 150 { // 150 pagamentos × 2 avisos = 300, sem duplicatas nem inversões
		p := simulador.Pagamento{ID: fmt.Sprintf("bor-%05d", i), Banco: "borealis", Status: simulador.StatusLiquidado}
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{}, rnd, time.Now())...)
	}
	lento := func(context.Context, receptor.Evento) error { time.Sleep(10 * time.Millisecond); return nil }
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	estados := receptor.NovosEstados()
	proc := receptor.NovoProcessador(50, 8, 3, estados, lento, log)
	rc := &receptor.Receptor{Segredos: []string{segredo}, Janela: 5 * time.Minute, Inbox: receptor.NovaInbox(), Processador: proc, Agora: time.Now, Log: log}
	srv := httptest.NewServer(rc.Handler())

	// Cada rodada manda os pendentes; os que voltam com 503 viram os pendentes da próxima.
	// Numa rodada entram mais que 50 porque os trabalhadores vão esvaziando a fila enquanto
	// as requisições chegam.
	pendentes := envios
	for rodada := 1; len(pendentes) > 0; rodada++ {
		recusados := enviarTodos(srv, pendentes)
		fmt.Printf("   rodada %d: %d enviados, %d recusados com 503 (o banco reenvia depois)\n", rodada, len(pendentes), len(recusados))
		pendentes = recusados
		time.Sleep(200 * time.Millisecond) // o "Retry-After" do banco, encurtado para a demo
	}
	proc.Esperar()
	liquidados := 0
	for _, st := range estados.Todos() {
		if st == simulador.StatusLiquidado {
			liquidados++
		}
	}
	fmt.Printf("   no fim: %d de 150 pagamentos liquidados, nenhum evento perdido, memória limitada à fila\n", liquidados)
}

// enviarTodos manda os envios em paralelo e devolve os que receberam 503.
// O channel "sem" (semáforo) limita a 32 requisições simultâneas: cada goroutine ocupa uma
// vaga antes de começar e a devolve ao terminar. O WaitGroup espera todas acabarem.
func enviarTodos(srv *httptest.Server, envios []simulador.Envio) []simulador.Envio {
	var mu sync.Mutex
	var recusados []simulador.Envio
	var wg sync.WaitGroup
	sem := make(chan struct{}, 32)
	for _, e := range envios {
		wg.Add(1)
		sem <- struct{}{}
		go func(e simulador.Envio) { // e passado como argumento: cada goroutine com a sua cópia
			defer wg.Done()
			defer func() { <-sem }()
			req, _ := http.NewRequest(http.MethodPost, srv.URL+"/webhooks", bytes.NewReader(e.Corpo))
			req.Header.Set(simulador.CabecalhoAssinatura, e.Assinatura)
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				return
			}
			resp.Body.Close()
			if resp.StatusCode == http.StatusServiceUnavailable {
				mu.Lock()
				recusados = append(recusados, e)
				mu.Unlock()
			}
		}(e)
	}
	wg.Wait()
	return recusados
}

// contarIntrusos conta os pagamentos que só mudaram por causa do atacante: ids que o banco
// nunca mandou (os replays usam ids "velho-N") e rejeitados que terminaram LIQUIDADO.
func contarIntrusos(status map[string]string, verdade map[string]string) int {
	n := 0
	for id, st := range status {
		if v, ok := verdade[id]; !ok || (v == simulador.StatusRejeitado && st == simulador.StatusLiquidado) {
			n++
		}
	}
	return n
}

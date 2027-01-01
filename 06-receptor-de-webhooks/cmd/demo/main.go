// Demo do receptor de webhooks: uma tempestade de avisos de status (duplicados, fora de
// ordem, forjados e reenviados de uma captura antiga) contra o receptor ingênuo e o robusto.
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

func tempestade() {
	fmt.Println("\n1. Tempestade: 200 pagamentos, 30% de duplicatas, 40% fora de ordem, 10 eventos forjados e 5 replays")
	rnd := rand.New(rand.NewPCG(7, 7))
	agora := time.Now()
	verdade := map[string]string{}
	var envios []simulador.Envio
	for i := range 200 {
		p := simulador.Pagamento{ID: fmt.Sprintf("aur-%05d", i), Banco: "aurora", Referencia: fmt.Sprintf("E2E%05d", i), Status: simulador.StatusLiquidado}
		if rnd.IntN(5) == 0 {
			p.Status = simulador.StatusRejeitado
		}
		verdade[p.ID] = p.Status
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{TaxaDuplicado: 0.3, TaxaForaDeOrdem: 0.4}, rnd, agora)...)
	}
	// Um atacante tenta marcar como LIQUIDADO pagamentos que o banco rejeitou.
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
	for i := range 5 {
		p := simulador.Pagamento{ID: fmt.Sprintf("velho-%d", i), Banco: "aurora", Status: simulador.StatusLiquidado}
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{}, rnd, agora.Add(-time.Hour))...)
	}
	rnd.Shuffle(len(envios), func(i, j int) { envios[i], envios[j] = envios[j], envios[i] })
	fmt.Printf("   %d requisições HTTP no total\n", len(envios))

	// Efeito de cada evento: avisar a API de pagamentos. Ela falha às vezes, e para um
	// pagamento específico fica fora do ar até alguém corrigir (vai para a DLQ).
	var efeitos atomic.Int64
	var corrigido atomic.Bool
	destino := func(_ context.Context, ev receptor.Evento) error {
		if ev.PagamentoID == "aur-00042" && !corrigido.Load() {
			return errors.New("API de pagamentos: pagamento travado por lock antigo")
		}
		efeitos.Add(1)
		return nil
	}

	// --- ingênuo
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

	// --- robusto
	efeitos.Store(0)
	estados := receptor.NovosEstados()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	proc := receptor.NovoProcessador(1000, 8, 3, estados, destino, log)
	rc := &receptor.Receptor{Segredos: []string{segredo}, Janela: 5 * time.Minute, Inbox: receptor.NovaInbox(), Processador: proc, Agora: time.Now, Log: log}
	enviarTodos(httptest.NewServer(rc.Handler()), envios)
	proc.Esperar()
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

func backpressure() {
	fmt.Println("\n2. Backpressure: 300 eventos de uma vez, fila de 50, 8 trabalhadores e efeito lento (10 ms)")
	rnd := rand.New(rand.NewPCG(1, 1))
	var envios []simulador.Envio
	for i := range 150 {
		p := simulador.Pagamento{ID: fmt.Sprintf("bor-%05d", i), Banco: "borealis", Status: simulador.StatusLiquidado}
		envios = append(envios, simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{}, rnd, time.Now())...)
	}
	lento := func(context.Context, receptor.Evento) error { time.Sleep(10 * time.Millisecond); return nil }
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	estados := receptor.NovosEstados()
	proc := receptor.NovoProcessador(50, 8, 3, estados, lento, log)
	rc := &receptor.Receptor{Segredos: []string{segredo}, Janela: 5 * time.Minute, Inbox: receptor.NovaInbox(), Processador: proc, Agora: time.Now, Log: log}
	srv := httptest.NewServer(rc.Handler())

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
func enviarTodos(srv *httptest.Server, envios []simulador.Envio) []simulador.Envio {
	var mu sync.Mutex
	var recusados []simulador.Envio
	var wg sync.WaitGroup
	sem := make(chan struct{}, 32)
	for _, e := range envios {
		wg.Add(1)
		sem <- struct{}{}
		go func(e simulador.Envio) {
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

func contarIntrusos(status map[string]string, verdade map[string]string) int {
	n := 0
	for id, st := range status {
		if v, ok := verdade[id]; !ok || (v == simulador.StatusRejeitado && st == simulador.StatusLiquidado) {
			n++
		}
	}
	return n
}

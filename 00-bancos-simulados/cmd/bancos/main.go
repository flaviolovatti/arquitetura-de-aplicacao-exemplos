// Comando que sobe os três bancos simulados numa porta só.
//
//	go run ./00-bancos-simulados/cmd/bancos -porta 8081 -webhook http://localhost:8086/webhooks
//
// Depois, mude o caos em tempo real:
//
//	curl -X PUT localhost:8081/admin/caos/aurora -d '{"latencia_ms":200,"taxa_erro":0.3}'
package main

import (
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
)

func main() {
	porta := flag.Int("porta", 8081, "porta HTTP")
	webhook := flag.String("webhook", "", "URL que recebe os webhooks de status (vazio = não envia)")
	segredo := flag.String("segredo", "segredo-de-exemplo", "segredo HMAC compartilhado com o receptor")
	flag.Parse()

	log := slog.New(slog.NewTextHandler(os.Stdout, nil))
	s := simulador.Novo(simulador.Config{
		// Caos inicial modesto: dá para ver o sistema funcionando antes de piorar as coisas.
		Caos: map[string]simulador.Caos{
			simulador.Aurora:   {LatenciaMs: 40, JitterMs: 30},
			simulador.Borealis: {LatenciaMs: 120, JitterMs: 80, TaxaErro: 0.05},
			simulador.Cerrado:  {LatenciaMs: 300, JitterMs: 200, TaxaErro: 0.10, LimitePorSegundo: 5},
		},
		URLWebhook:     *webhook,
		SegredoWebhook: *segredo,
		CaosWebhook:    simulador.CaosWebhook{TaxaDuplicado: 0.2, TaxaForaDeOrdem: 0.2, AtrasoMs: 300},
		Log:            log,
	})
	endereco := fmt.Sprintf(":%d", *porta)
	log.Info("bancos simulados no ar", "endereco", endereco, "webhook", *webhook)
	if err := http.ListenAndServe(endereco, s.Handler()); err != nil {
		log.Error("servidor parou", "erro", err)
		os.Exit(1)
	}
}

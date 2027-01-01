// Serviço do conector bancário.
//
//	go run ./01-conector-bancario/cmd/conector -bancos http://localhost:8081 -risk http://localhost:8083
//
// Exemplos:
//
//	curl localhost:8082/v1/contas/aurora/ana-001/saldo
//	curl -X POST localhost:8082/v1/pagamentos -d '{"banco":"borealis","conta":"ana-101","centavos":1500,"destino":"loja","referencia":"E2E-123"}'
//	curl localhost:8082/metrics
package main

import (
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/adaptadores"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/api"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/resiliencia"
)

func main() {
	porta := flag.Int("porta", 8082, "porta HTTP")
	urlBancos := flag.String("bancos", "http://localhost:8081", "URL dos bancos simulados")
	urlRisk := flag.String("risk", "", "URL da Risk Engine para ingestão de saldos (vazio = não publica)")
	degrau := flag.Int("degrau", 4, "nível de resiliência (1 a 4)")
	flag.Parse()

	// Logs estruturados em JSON: é o formato que agregadores (Loki, Elastic, Datadog) indexam.
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	metricas := resiliencia.NovasMetricas(log)

	// Um único http.Client para todos os bancos: ele mantém o pool de conexões (keep-alive).
	// Criar um cliente por requisição é um erro comum que esgota portas sob carga.
	cliente := &http.Client{Transport: &http.Transport{MaxIdleConnsPerHost: 50, IdleConnTimeout: 90 * time.Second}}

	// Cada banco tem seus próprios limites: o Cerrado é lento e aceita poucas requisições.
	limites := map[string]resiliencia.Limites{
		"aurora":   {TimeoutPorTentativa: 800 * time.Millisecond, ChamadasSimultaneas: 50},
		"borealis": {TimeoutPorTentativa: 1500 * time.Millisecond, ChamadasSimultaneas: 30},
		"cerrado":  {TimeoutPorTentativa: 2 * time.Second, ChamadasSimultaneas: 5, RequisicoesPorSeg: 5},
	}
	bancos := map[string]conector.Banco{}
	for _, b := range adaptadores.Todos(*urlBancos, cliente) {
		bancos[b.Nome()] = resiliencia.Montar(b, resiliencia.Degrau(*degrau), limites[b.Nome()], metricas, log)
	}

	var publicador api.PublicadorDeSaldos = api.NaoPublica{}
	if *urlRisk != "" {
		publicador = api.NovoPublicadorHTTP(*urlRisk, 1000, log)
	}
	srv := &api.Servidor{Bancos: bancos, Publicador: publicador, Metricas: metricas, PrazoTotal: 5 * time.Second, Log: log}

	endereco := fmt.Sprintf(":%d", *porta)
	log.Info("conector bancário no ar", "endereco", endereco, "degrau", *degrau, "bancos", *urlBancos, "risk", *urlRisk)
	servidor := &http.Server{Addr: endereco, Handler: srv.Handler(), ReadHeaderTimeout: 5 * time.Second}
	if err := servidor.ListenAndServe(); err != nil {
		log.Error("servidor parou", "erro", err)
		os.Exit(1)
	}
}

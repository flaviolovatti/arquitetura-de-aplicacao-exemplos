// Serviço do conector bancário: o processo que roda de verdade na porta 8082. Junta as peças
// dos outros pacotes: cria os adaptadores (adaptadores/), embrulha cada um com a resiliência
// do degrau escolhido (resiliencia.Montar), liga o publicador de saldos para a Risk Engine e
// sobe a API HTTP (api/). Precisa do simulador de bancos (00-bancos-simulados) no ar.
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

// main lê as opções da linha de comando, monta o conector e serve HTTP até o processo parar.
func main() {
	// flag.Int devolve um ponteiro; o valor só é preenchido depois de flag.Parse(), por isso
	// o uso é *porta, *degrau...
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
	// O timeout por tentativa fica acima da latência normal de cada banco no simulador (a
	// Aurora responde em dezenas de ms, o Cerrado em até ~500 ms) e abaixo do prazo total de
	// 5 s, para caber mais de uma tentativa. O limite de 5/s do Cerrado é o mesmo do simulador.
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
	// PrazoTotal de 5 s: nenhum pedido ao conector dura mais que isso, com retries e tudo.
	srv := &api.Servidor{Bancos: bancos, Publicador: publicador, Metricas: metricas, PrazoTotal: 5 * time.Second, Log: log}

	endereco := fmt.Sprintf(":%d", *porta)
	log.Info("conector bancário no ar", "endereco", endereco, "degrau", *degrau, "bancos", *urlBancos, "risk", *urlRisk)
	// ReadHeaderTimeout protege o próprio conector: sem ele, um cliente que manda o cabeçalho
	// byte a byte (ataque "slowloris") prende uma conexão para sempre.
	servidor := &http.Server{Addr: endereco, Handler: srv.Handler(), ReadHeaderTimeout: 5 * time.Second}
	if err := servidor.ListenAndServe(); err != nil {
		log.Error("servidor parou", "erro", err)
		os.Exit(1)
	}
}

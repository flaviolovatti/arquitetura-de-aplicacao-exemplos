// Serviço receptor de webhooks: o programa que fica no ar na porta 8086 e recebe os avisos
// do banco simulado (exemplo 00). Este arquivo só monta as peças do pacote receptor: escolhe o
// efeito (DestinoAPI, que avisa a API de pagamentos do exemplo 03, ou só um log), cria o
// Processador e o Receptor e sobe o servidor HTTP. Toda a lógica está em ../../receptor.
//
//	go run ./06-receptor-de-webhooks/cmd/receptor -porta 8086 -api http://localhost:8084
//	go run ./00-bancos-simulados/cmd/bancos -webhook http://localhost:8086/webhooks
//
// Depois de alguns pagamentos no simulador: curl localhost:8086/admin/estados e /metrics.
// Com -api vazio o receptor só registra os eventos, sem avisar ninguém.
package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/06-receptor-de-webhooks/receptor"
)

func main() {
	// flag lê as opções da linha de comando (-porta, -api, -segredos); cada uma devolve um
	// ponteiro, lido com *porta depois de flag.Parse().
	porta := flag.Int("porta", 8086, "porta HTTP")
	api := flag.String("api", "http://localhost:8084", "API de pagamentos (exemplo 03) a avisar; vazio = só registrar")
	segredos := flag.String("segredos", "segredo-de-exemplo", "segredos HMAC aceitos, separados por vírgula (rotação)")
	flag.Parse()

	log := slog.New(slog.NewJSONHandler(os.Stdout, nil)) // log estruturado: uma linha JSON por evento
	// O efeito de cada mudança de status: avisar a API de pagamentos, que move o pagamento e
	// encerra a reserva na Risk Engine (exemplo 02). Sem API, só registra.
	destino := receptor.DestinoAPI(*api, nil)
	if *api == "" {
		destino = func(_ context.Context, ev receptor.Evento) error {
			log.Info("status aplicado", "pagamento", ev.PagamentoID, "status", ev.Status, "versao", ev.Versao)
			return nil
		}
	}
	// Fila de 1000 eventos, 8 trabalhadores, 5 tentativas do efeito antes da DLQ. A fila é o
	// que cabe de rajada; passando disso, o banco recebe 503 e reenvia depois.
	proc := receptor.NovoProcessador(1000, 8, 5, receptor.NovosEstados(), destino, log)
	rc := &receptor.Receptor{Segredos: strings.Split(*segredos, ","), Janela: 5 * time.Minute, Inbox: receptor.NovaInbox(),
		Processador: proc, Agora: time.Now, Log: log}

	endereco := fmt.Sprintf(":%d", *porta)
	log.Info("receptor de webhooks no ar", "endereco", endereco)
	// ReadHeaderTimeout: um cliente que abre a conexão e manda os cabeçalhos devagar (ataque
	// "slowloris") é derrubado em 5 s, em vez de prender uma conexão para sempre.
	srv := &http.Server{Addr: endereco, Handler: rc.Handler(), ReadHeaderTimeout: 5 * time.Second}
	if err := srv.ListenAndServe(); err != nil {
		log.Error("servidor parou", "erro", err)
		os.Exit(1)
	}
}

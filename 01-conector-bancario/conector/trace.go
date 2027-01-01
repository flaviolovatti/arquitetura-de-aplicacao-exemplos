package conector

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"strings"
)

// Propagação de contexto de rastreamento no formato W3C Trace Context (cabeçalho traceparent).
// É o mesmo formato que o OpenTelemetry usa. Aqui está escrito à mão, em poucas linhas, para
// mostrar que não há mágica: um identificador que entra na requisição, vai no contexto e
// sai em toda chamada para fora e em toda linha de log.
//
// Exercício: trocar isto pelo SDK do OpenTelemetry (go.opentelemetry.io/otel) e exportar
// para o Grafana do docker-compose. O formato do cabeçalho continua o mesmo.

type chaveTrace struct{}

// Traceparent é "00-<trace-id 32 hex>-<span-id 16 hex>-01".
func NovoTraceparent() string {
	return "00-" + aleatorioHex(16) + "-" + aleatorioHex(8) + "-01"
}

// FilhoDe gera um novo span dentro do mesmo trace: mantém o trace-id, troca o span-id.
func FilhoDe(pai string) string {
	partes := strings.Split(pai, "-")
	if len(partes) != 4 || len(partes[1]) != 32 {
		return NovoTraceparent()
	}
	return "00-" + partes[1] + "-" + aleatorioHex(8) + "-01"
}

// TraceID devolve só a parte do trace (o que aparece nos logs para correlacionar).
func TraceID(traceparent string) string {
	partes := strings.Split(traceparent, "-")
	if len(partes) != 4 {
		return ""
	}
	return partes[1]
}

func ComTrace(ctx context.Context, traceparent string) context.Context {
	return context.WithValue(ctx, chaveTrace{}, traceparent)
}

func TraceDe(ctx context.Context) string {
	v, _ := ctx.Value(chaveTrace{}).(string)
	return v
}

func aleatorioHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

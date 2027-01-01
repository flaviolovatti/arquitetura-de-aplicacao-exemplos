// trace.go: o identificador de rastreamento que acompanha cada requisição. A API (api/api.go)
// lê ou cria o traceparent e o guarda no contexto com ComTrace; os adaptadores
// (adaptadores/comum.go) o repassam ao banco com FilhoDe; as métricas e os logs
// (resiliencia/montagem.go) gravam o TraceID em cada linha. Com isso, uma busca pelo trace-id
// junta tudo o que aconteceu com uma requisição, em todos os serviços.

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

// chaveTrace é a chave do valor no contexto. Um tipo próprio e não exportado garante que
// nenhum outro pacote consiga ler ou sobrescrever o valor por acidente usando a mesma chave
// (com uma string como "trace", qualquer pacote poderia colidir).
type chaveTrace struct{}

// NovoTraceparent cria um traceparent para uma requisição que chegou sem nenhum.
// O formato é "00-<trace-id 32 hex>-<span-id 16 hex>-01": versão 00, um trace-id que
// identifica a requisição inteira, um span-id que identifica este trecho dela, e a flag 01
// ("amostrado": vale registrar). 16 e 8 são bytes, que viram 32 e 16 caracteres hexadecimais.
func NovoTraceparent() string {
	return "00-" + aleatorioHex(16) + "-" + aleatorioHex(8) + "-01"
}

// FilhoDe gera um novo span dentro do mesmo trace: mantém o trace-id, troca o span-id.
// Um span é um trecho da requisição (aqui, a chamada ao banco). Mesmo trace-id = mesma
// história; span-id novo = um capítulo novo dela.
func FilhoDe(pai string) string {
	partes := strings.Split(pai, "-")
	// Cabeçalho malformado vindo de fora: em vez de propagar lixo, começa um trace novo.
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

// ComTrace devolve um contexto filho com o traceparent guardado. Contextos em Go são
// imutáveis: WithValue não altera ctx, cria outro que "herda" tudo dele mais este valor.
func ComTrace(ctx context.Context, traceparent string) context.Context {
	return context.WithValue(ctx, chaveTrace{}, traceparent)
}

// TraceDe lê o traceparent guardado por ComTrace, ou "" se não houver.
func TraceDe(ctx context.Context) string {
	// .(string) é uma asserção de tipo; na forma com duas variáveis ela não entra em pânico
	// quando o valor não existe: só devolve "" e false.
	v, _ := ctx.Value(chaveTrace{}).(string)
	return v
}

// aleatorioHex sorteia n bytes e os devolve em hexadecimal (2n caracteres).
func aleatorioHex(n int) string {
	b := make([]byte, n)
	// crypto/rand e não math/rand: ids de trace não devem ser previsíveis nem colidir entre
	// processos que começaram no mesmo instante. O erro é ignorado porque, desde o Go 1.24,
	// rand.Read sempre devolve nil (se o sistema não tiver aleatoriedade, o programa para).
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

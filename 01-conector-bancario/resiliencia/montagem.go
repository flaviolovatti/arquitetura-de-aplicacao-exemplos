package resiliencia

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"sort"
	"sync"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/01-conector-bancario/conector"
)

// ================================================================ Métricas

// Metricas conta chamadas por banco, operação e resultado, e guarda um histograma de
// latência. Escreve no formato de texto do Prometheus, que o OpenTelemetry Collector e o
// Grafana do docker-compose sabem ler. Em produção você usaria o SDK do OpenTelemetry;
// o formato e as perguntas que as métricas respondem são os mesmos.
type Metricas struct {
	mu        sync.Mutex
	contagem  map[string]int
	latencias map[string][]time.Duration
	Log       *slog.Logger
}

func NovasMetricas(log *slog.Logger) *Metricas {
	return &Metricas{contagem: map[string]int{}, latencias: map[string][]time.Duration{}, Log: log}
}

func (m *Metricas) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	inicio := time.Now()
	err := f(ctx)
	dur := time.Since(inicio)
	resultado := "ok"
	if err != nil {
		resultado = conector.Tipo(err).String()
		switch err {
		case conector.ErrCircuitoAberto:
			resultado = "circuito_aberto"
		case conector.ErrAnteparoCheio:
			resultado = "anteparo_cheio"
		}
	}
	chave := fmt.Sprintf(`banco="%s",operacao="%s",resultado="%s"`, op.Banco, op.Nome, resultado)
	m.mu.Lock()
	m.contagem[chave]++
	m.latencias[op.Banco+"|"+op.Nome] = append(m.latencias[op.Banco+"|"+op.Nome], dur)
	m.mu.Unlock()
	if m.Log != nil {
		m.Log.Info("chamada ao banco", "banco", op.Banco, "operacao", op.Nome, "resultado", resultado,
			"duracao_ms", dur.Milliseconds(), "trace_id", conector.TraceID(conector.TraceDe(ctx)))
	}
	return err
}

// Percentil devolve o percentil p (0..100) da latência de uma operação.
func (m *Metricas) Percentil(banco, operacao string, p float64) time.Duration {
	m.mu.Lock()
	lat := append([]time.Duration(nil), m.latencias[banco+"|"+operacao]...)
	m.mu.Unlock()
	if len(lat) == 0 {
		return 0
	}
	sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
	return lat[min(len(lat)-1, int(float64(len(lat))*p/100))]
}

// EscreverPrometheus expõe os contadores e percentis em texto.
func (m *Metricas) EscreverPrometheus(w io.Writer) {
	m.mu.Lock()
	chaves := make([]string, 0, len(m.contagem))
	for k := range m.contagem {
		chaves = append(chaves, k)
	}
	ops := make([]string, 0, len(m.latencias))
	for k := range m.latencias {
		ops = append(ops, k)
	}
	m.mu.Unlock()
	sort.Strings(chaves)
	sort.Strings(ops)
	fmt.Fprintln(w, "# TYPE conector_chamadas_total counter")
	for _, k := range chaves {
		m.mu.Lock()
		v := m.contagem[k]
		m.mu.Unlock()
		fmt.Fprintf(w, "conector_chamadas_total{%s} %d\n", k, v)
	}
	fmt.Fprintln(w, "# TYPE conector_latencia_segundos summary")
	for _, k := range ops {
		var banco, op string
		for i := range k {
			if k[i] == '|' {
				banco, op = k[:i], k[i+1:]
			}
		}
		for _, q := range []float64{50, 99} {
			fmt.Fprintf(w, "conector_latencia_segundos{banco=\"%s\",operacao=\"%s\",quantile=\"%.2f\"} %.4f\n",
				banco, op, q/100, m.Percentil(banco, op, q).Seconds())
		}
	}
}

// ================================================================ Degraus

// <regiao degraus>

// Degrau escolhe quanta resiliência aplicar. A demo roda o mesmo cenário em cada degrau para
// mostrar o que cada camada resolve e o que ela ainda deixa passar.
//
//	1 ingênuo: chamada direta. Um banco que trava prende o chamador até ele desistir.
//	2 timeout + retry para tudo: resolve o travamento, mas repete POST ambíguo (paga duas vezes)
//	  e multiplica o tráfego justamente no banco que está mal.
//	3 retry com critério + resolução de ambiguidade + disjuntor + anteparo.
//	4 degrau 3 + limitador do lado do cliente (respeita o limite do banco antes de tomar 429).
type Degrau int

// Limites descreve os números de cada banco (num sistema real, viriam de configuração).
type Limites struct {
	TimeoutPorTentativa time.Duration
	ChamadasSimultaneas int
	RequisicoesPorSeg   int
}

// Montar embrulha um adaptador com as camadas do degrau escolhido.
func Montar(b conector.Banco, d Degrau, lim Limites, m *Metricas, log *slog.Logger) conector.Banco {
	switch d {
	case 1:
		return Decorar(b, m)
	case 2:
		return Decorar(b, Pilha{m, &Retry{Tentativas: 4, Base: 50 * time.Millisecond, Teto: 50 * time.Millisecond, Ingenuo: true},
			Timeout{lim.TimeoutPorTentativa}})
	}
	disjuntor := &Disjuntor{LimiarDeFalhas: 5, Pausa: 2 * time.Second, AoMudar: func(banco string, de, para EstadoDoDisjuntor) {
		if log != nil {
			log.Warn("disjuntor mudou de estado", "banco", banco, "de", de.String(), "para", para.String())
		}
	}}
	internas := Pilha{disjuntor}
	if d >= 4 && lim.RequisicoesPorSeg > 0 {
		internas = append(internas, NovoLimitador(lim.RequisicoesPorSeg))
	}
	internas = append(internas, NovoAnteparo(lim.ChamadasSimultaneas), Timeout{lim.TimeoutPorTentativa})

	protegido := Decorar(b, internas)
	resolvido := &ResolverAmbiguidade{Banco: protegido, EsperaConsulta: 100 * time.Millisecond}
	return Decorar(resolvido, Pilha{m, &Retry{Tentativas: 3, Base: 100 * time.Millisecond, Teto: time.Second}})
}

// </regiao degraus>

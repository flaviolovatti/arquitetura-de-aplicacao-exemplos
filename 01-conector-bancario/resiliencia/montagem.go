// montagem.go: as métricas (a camada mais externa, que registra o resultado final de cada
// pedido) e a função Montar, que decide quais políticas entram e em que ordem, conforme o
// degrau. É aqui que as peças de politicas.go e disjuntor.go viram um conector. cmd/conector
// e cmd/demo chamam Montar uma vez por banco.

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

// Metricas conta chamadas por banco, operação e resultado, e guarda as latências
// recentes. Escreve no formato de texto do Prometheus, que o OpenTelemetry Collector e o
// Grafana do docker-compose sabem ler. Em produção você usaria o SDK do OpenTelemetry;
// o formato e as perguntas que as métricas respondem são os mesmos.
//
// As latências ficam numa janela circular de tamanho fixo por operação (as últimas 4096
// chamadas), e não numa fatia que só cresce: num serviço que roda dias, guardar tudo seria
// um vazamento de memória. A alternativa seria um histograma por baldes, como o do
// Prometheus (só contagens por faixa: "quantas levaram até 50 ms, até 100 ms..."), que usa
// ainda menos memória e pode ser somado entre réplicas, mas só dá o percentil aproximado
// pela largura do balde. Escolhemos a janela porque o conector publica um summary (quantis
// já calculados), as demos comparam p99 exatos entre degraus e 4096 amostras cabem em 32 KiB;
// o preço é que o percentil descreve as chamadas recentes, não o histórico inteiro, e não
// se soma entre instâncias.
type Metricas struct {
	mu        sync.Mutex
	contagem  map[string]int     // chave: os rótulos Prometheus (banco, operação, resultado)
	latencias map[string]*janela // chave: "banco|operação"
	Log       *slog.Logger       // nil = não escreve log por chamada
}

// NovasMetricas cria as métricas. Mapas em Go precisam ser criados (map[...]{}) antes do uso:
// escrever num mapa nil entra em pânico.
func NovasMetricas(log *slog.Logger) *Metricas {
	return &Metricas{contagem: map[string]int{}, latencias: map[string]*janela{}, Log: log}
}

// Executar mede f: quanto tempo levou e como terminou. Como Metricas fica por fora do Retry,
// a duração inclui todas as tentativas e esperas: é a latência que o cliente sentiu.
func (m *Metricas) Executar(ctx context.Context, op Operacao, f func(context.Context) error) error {
	inicio := time.Now()
	err := f(ctx)
	dur := time.Since(inicio)
	resultado := "ok"
	if err != nil {
		resultado = conector.Tipo(err).String()
		// Comparação direta (err == sentinela) funciona porque as proteções devolvem o erro
		// sem embrulhar. Se algum dia forem embrulhadas, isto precisa virar errors.Is.
		switch err {
		case conector.ErrCircuitoAberto:
			resultado = "circuito_aberto"
		case conector.ErrAnteparoCheio:
			resultado = "anteparo_cheio"
		}
	}
	chave := fmt.Sprintf(`banco="%s",operacao="%s",resultado="%s"`, op.Banco, op.Nome, resultado)
	// Trava só para atualizar os mapas, não durante f: senão as chamadas seriam feitas uma por vez.
	m.mu.Lock()
	m.contagem[chave]++
	m.mu.Unlock()
	m.registrarLatencia(op.Banco, op.Nome, dur)
	if m.Log != nil {
		// slog: log estruturado (pares chave-valor), que vira JSON no cmd/conector. O trace_id
		// liga esta linha às do banco e dos outros serviços que atenderam o mesmo pedido.
		m.Log.Info("chamada ao banco", "banco", op.Banco, "operacao", op.Nome, "resultado", resultado,
			"duracao_ms", dur.Milliseconds(), "trace_id", conector.TraceID(conector.TraceDe(ctx)))
	}
	return err
}

// <regiao janela-de-latencias>

// tamanhoDaJanela é quantas latências recentes cada operação guarda: 4096 durações de 8
// bytes são 32 KiB por operação, não importa quantos dias o serviço fique no ar.
const tamanhoDaJanela = 4096

// janela é um buffer circular: uma fatia de tamanho fixo e a posição da próxima escrita.
// Quando enche, a amostra nova sobrescreve a mais antiga, então a janela sempre tem as
// últimas tamanhoDaJanela chamadas. Nada cresce depois do primeiro preenchimento.
type janela struct {
	amostras []time.Duration
	proxima  int // onde a próxima amostra entra; volta a 0 ao chegar no fim
}

func (j *janela) registrar(d time.Duration) {
	if len(j.amostras) < tamanhoDaJanela {
		j.amostras = append(j.amostras, d) // ainda enchendo
		return
	}
	j.amostras[j.proxima] = d
	j.proxima = (j.proxima + 1) % tamanhoDaJanela
}

// registrarLatencia guarda uma amostra na janela da operação (criada na primeira chamada).
func (m *Metricas) registrarLatencia(banco, operacao string, dur time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	j, ok := m.latencias[banco+"|"+operacao]
	if !ok {
		// Capacidade reservada de uma vez: deixado por conta do append, o Go dobraria a
		// fatia ao encher e passaria do teto (4096 viraria 5120 ou 8192).
		j = &janela{amostras: make([]time.Duration, 0, tamanhoDaJanela)}
		m.latencias[banco+"|"+operacao] = j
	}
	j.registrar(dur)
}

// amostrasGuardadas diz quanta memória a janela ocupa (em amostras); existe para o teste.
func (m *Metricas) amostrasGuardadas(banco, operacao string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	if j, ok := m.latencias[banco+"|"+operacao]; ok {
		return cap(j.amostras)
	}
	return 0
}

// </regiao janela-de-latencias>

// Percentil devolve o percentil p (0..100) da latência de uma operação, calculado sobre as
// últimas tamanhoDaJanela chamadas. O p99 é o valor abaixo do qual ficam 99% das chamadas:
// mede a cauda, os 1% mais lentos, que a média esconde. Com 200 chamadas, o p99 é a 199ª
// mais rápida (o índice 198, contando do zero).
func (m *Metricas) Percentil(banco, operacao string, p float64) time.Duration {
	m.mu.Lock()
	// Copia a janela antes de ordenar: ordenar a original bagunçaria a ordem circular (onde
	// está a mais antiga) e, fora do mutex, correria com quem está registrando em paralelo.
	var lat []time.Duration
	if j, ok := m.latencias[banco+"|"+operacao]; ok {
		lat = append(lat, j.amostras...)
	}
	m.mu.Unlock()
	if len(lat) == 0 {
		return 0
	}
	sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
	return lat[min(len(lat)-1, int(float64(len(lat))*p/100))]
}

// EscreverPrometheus expõe os contadores e percentis em texto, no formato que o Prometheus
// lê de /metrics (nome{rótulo="valor"} número, uma linha por série). Um counter só cresce;
// um summary traz quantis já calculados.
func (m *Metricas) EscreverPrometheus(w io.Writer) {
	// Copia as chaves sob o mutex e escreve depois, sem ele: escrever na rede pode demorar, e
	// enquanto isso as chamadas aos bancos não conseguiriam registrar nada.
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
	// Mapas em Go não têm ordem de iteração garantida; ordenar deixa a saída estável.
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
//
// No degrau 3 e 4 o resultado tem duas pilhas, nesta ordem de fora para dentro:
// Metricas → Retry → ResolverAmbiguidade → Disjuntor → [Limitador] → Anteparo → Timeout → adaptador.
// O Retry fica por fora do disjuntor para que cada tentativa passe por ele (e conte); o
// resolver fica entre os dois para que a consulta dele também passe pelo disjuntor.
func Montar(b conector.Banco, d Degrau, lim Limites, m *Metricas, log *slog.Logger) conector.Banco {
	switch d {
	case 1:
		return Decorar(b, m)
	case 2:
		// Retry ingênuo: 4 tentativas, espera curta e quase fixa, repete até POST ambíguo.
		return Decorar(b, Pilha{m, &Retry{Tentativas: 4, Base: 50 * time.Millisecond, Teto: 50 * time.Millisecond, Ingenuo: true},
			Timeout{lim.TimeoutPorTentativa}})
	}
	// 5 falhas seguidas e 2 s de pausa: números didáticos, pequenos para a demo mostrar o
	// disjuntor abrindo e fechando em segundos. Em produção, viriam de medição de cada banco.
	disjuntor := &Disjuntor{LimiarDeFalhas: 5, Pausa: 2 * time.Second, AoMudar: func(banco string, de, para EstadoDoDisjuntor) {
		if log != nil {
			log.Warn("disjuntor mudou de estado", "banco", banco, "de", de.String(), "para", para.String())
		}
	}}
	internas := Pilha{disjuntor}
	if d >= 4 && lim.RequisicoesPorSeg > 0 {
		internas = append(internas, NovoLimitador(lim.RequisicoesPorSeg))
	}
	// O anteparo fica por dentro do limitador: uma chamada esperando ficha não ocupa vaga.
	// O timeout fica por último, colado no banco, para medir só a tentativa em si.
	internas = append(internas, NovoAnteparo(lim.ChamadasSimultaneas), Timeout{lim.TimeoutPorTentativa})

	protegido := Decorar(b, internas)
	resolvido := &ResolverAmbiguidade{Banco: protegido, EsperaConsulta: 100 * time.Millisecond}
	// 3 tentativas no total (a primeira e até duas repetições), esperas sorteadas de até 100 ms,
	// 200 ms... limitadas a 1 s.
	return Decorar(resolvido, Pilha{m, &Retry{Tentativas: 3, Base: 100 * time.Millisecond, Teto: time.Second}})
}

// </regiao degraus>

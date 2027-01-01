package simulador

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"strconv"
	"sync"
	"time"
)

// CaosWebhook descreve os defeitos de entrega que todo banco real tem em algum momento.
// A entrega de webhook é "pelo menos uma vez": duplicar e desordenar é esperado, não exceção.
type CaosWebhook struct {
	TaxaDuplicado          float64 `json:"taxa_duplicado"`           // reenvia o mesmo evento
	TaxaForaDeOrdem        float64 `json:"taxa_fora_de_ordem"`       // troca a ordem dos eventos de um pagamento
	TaxaAssinaturaInvalida float64 `json:"taxa_assinatura_invalida"` // simula um atacante ou um segredo rotacionado
	AtrasoMs               int     `json:"atraso_ms"`                // espera antes de cada envio
}

// Evento é o aviso de mudança de status. Versao cresce a cada mudança do mesmo pagamento:
// é ela que permite ao receptor descartar um evento velho que chegou atrasado.
type Evento struct {
	IDEvento    string    `json:"id_evento"`
	Banco       string    `json:"banco"`
	PagamentoID string    `json:"pagamento_id"`
	Referencia  string    `json:"referencia"`
	Status      string    `json:"status"`
	Versao      int       `json:"versao"`
	OcorridoEm  time.Time `json:"ocorrido_em"`
}

// Envio é um evento pronto para sair: corpo serializado e cabeçalho de assinatura.
type Envio struct {
	Corpo      []byte
	Assinatura string
}

// CabecalhoAssinatura é o nome do cabeçalho HTTP com a assinatura.
const CabecalhoAssinatura = "X-Assinatura"

// <regiao assinar>

// Assinar calcula a assinatura no formato "t=<unix>,v1=<hex>", o mesmo esquema que vários
// provedores de pagamento usam. O timestamp entra na conta para impedir replay: um atacante
// que capture um webhook não consegue reenviá-lo uma hora depois, porque o receptor recusa
// timestamps antigos, e não consegue trocar o timestamp sem invalidar a assinatura.
func Assinar(segredo string, t time.Time, corpo []byte) string {
	ts := strconv.FormatInt(t.Unix(), 10)
	mac := hmac.New(sha256.New, []byte(segredo))
	mac.Write([]byte(ts))
	mac.Write([]byte("."))
	mac.Write(corpo)
	return fmt.Sprintf("t=%s,v1=%s", ts, hex.EncodeToString(mac.Sum(nil)))
}

// </regiao assinar>

// GerarEnvios monta os eventos de um pagamento já finalizado, aplicando o caos.
// É uma função pura (dado o mesmo sorteador, devolve o mesmo resultado) para que a demo do
// receptor de webhooks e os testes possam usá-la sem rede.
func GerarEnvios(p Pagamento, segredo string, caos CaosWebhook, rnd *rand.Rand, agora time.Time) []Envio {
	eventos := []Evento{
		{Status: StatusEmProcessamento, Versao: 2},
		{Status: p.Status, Versao: 3},
	}
	for i := range eventos {
		eventos[i].IDEvento = fmt.Sprintf("evt-%s-v%d", p.ID, eventos[i].Versao)
		eventos[i].Banco = p.Banco
		eventos[i].PagamentoID = p.ID
		eventos[i].Referencia = p.Referencia
		eventos[i].OcorridoEm = agora.Add(time.Duration(i) * time.Second)
	}
	if rnd.Float64() < caos.TaxaForaDeOrdem {
		eventos[0], eventos[1] = eventos[1], eventos[0]
	}
	var envios []Envio
	for _, e := range eventos {
		corpo, _ := json.Marshal(e)
		env := Envio{Corpo: corpo, Assinatura: Assinar(segredo, agora, corpo)}
		if rnd.Float64() < caos.TaxaAssinaturaInvalida {
			env.Assinatura = Assinar("segredo-errado", agora, corpo)
		}
		envios = append(envios, env)
		if rnd.Float64() < caos.TaxaDuplicado {
			envios = append(envios, env)
		}
	}
	return envios
}

// Emissor manda os webhooks por HTTP, com retry do lado do banco: se o receptor não
// responder 2xx, o banco tenta de novo (mais uma fonte de duplicatas).
type Emissor struct {
	url     string
	segredo string
	caos    CaosWebhook
	mu      sync.Mutex
	rnd     *rand.Rand
	cliente *http.Client
	log     *slog.Logger
}

func NovoEmissor(url, segredo string, caos CaosWebhook, semente uint64, log *slog.Logger) *Emissor {
	return &Emissor{url: url, segredo: segredo, caos: caos, rnd: rand.New(rand.NewPCG(semente, 7)),
		cliente: &http.Client{Timeout: 5 * time.Second}, log: log}
}

// EmitirCiclo manda todos os eventos de um pagamento, em sequência.
func (e *Emissor) EmitirCiclo(p Pagamento) {
	e.mu.Lock()
	envios := GerarEnvios(p, e.segredo, e.caos, e.rnd, time.Now())
	e.mu.Unlock()
	for _, env := range envios {
		time.Sleep(time.Duration(e.caos.AtrasoMs) * time.Millisecond)
		e.enviar(env)
	}
}

func (e *Emissor) enviar(env Envio) {
	for tentativa := 1; tentativa <= 3; tentativa++ {
		req, _ := http.NewRequest(http.MethodPost, e.url, bytes.NewReader(env.Corpo))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set(CabecalhoAssinatura, env.Assinatura)
		resp, err := e.cliente.Do(req)
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode < 300 {
				return
			}
			if resp.StatusCode < 500 && resp.StatusCode != http.StatusTooManyRequests {
				return // 4xx: o receptor recusou de propósito, não adianta insistir
			}
		}
		time.Sleep(time.Duration(tentativa*200) * time.Millisecond)
	}
	e.log.Warn("webhook não entregue após 3 tentativas", "url", e.url)
}

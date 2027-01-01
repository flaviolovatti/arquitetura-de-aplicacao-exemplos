// Webhooks: o jeito de um banco avisar, por conta própria, que o status de um pagamento
// mudou. Em vez de o cliente perguntar de tempos em tempos ("já liquidou?"), o banco faz um
// POST para uma URL combinada. Este arquivo monta esses avisos (GerarEnvios), assina cada
// um com HMAC (Assinar) e os entrega com retry (Emissor), aplicando o caos da entrega:
// duplicados, fora de ordem, assinatura inválida e atraso.
//
// Quem chama: servidor.go, em avancar, depois de cada pagamento. Quem recebe: o receptor
// de webhooks (06), que usa Assinar e GerarEnvios nos testes e na demo dele.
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
// Cada taxa vai de 0 a 1 e é sorteada de forma independente, por pagamento ou por evento.
type CaosWebhook struct {
	TaxaDuplicado          float64 `json:"taxa_duplicado"`           // reenvia o mesmo evento
	TaxaForaDeOrdem        float64 `json:"taxa_fora_de_ordem"`       // troca a ordem dos eventos de um pagamento
	TaxaAssinaturaInvalida float64 `json:"taxa_assinatura_invalida"` // simula um atacante ou um segredo rotacionado
	AtrasoMs               int     `json:"atraso_ms"`                // espera antes de cada envio
}

// Evento é o aviso de mudança de status. Versao cresce a cada mudança do mesmo pagamento:
// é ela que permite ao receptor descartar um evento velho que chegou atrasado.
// O formato é o contrato 4.6 da ESPECIFICACAO.md.
type Evento struct {
	IDEvento    string    `json:"id_evento"` // evt-aur-00017-v3: identifica o AVISO; uma duplicata repete o mesmo id
	Banco       string    `json:"banco"`
	PagamentoID string    `json:"pagamento_id"`
	Referencia  string    `json:"referencia"` // EndToEndId: é por ela que a API de pagamentos (03) acha o pedido
	Status      string    `json:"status"`
	Versao      int       `json:"versao"` // 1 seria o RECEBIDO (implícito na resposta do POST); 2 e 3 vão por webhook
	OcorridoEm  time.Time `json:"ocorrido_em"`
}

// Envio é um evento pronto para sair: corpo serializado e cabeçalho de assinatura.
type Envio struct {
	Corpo      []byte
	Assinatura string
}

// CabecalhoAssinatura é o nome do cabeçalho HTTP com a assinatura. O receptor (06) lê
// este mesmo cabeçalho; mudar o nome aqui quebra a verificação lá.
const CabecalhoAssinatura = "X-Assinatura"

// <regiao assinar>

// Assinar calcula a assinatura no formato "t=<unix>,v1=<hex>", o mesmo esquema que vários
// provedores de pagamento usam. O timestamp entra na conta para impedir replay: um atacante
// que capture um webhook não consegue reenviá-lo uma hora depois, porque o receptor recusa
// timestamps antigos, e não consegue trocar o timestamp sem invalidar a assinatura.
//
// HMAC-SHA256 é um "carimbo" calculado com um segredo que só o banco e o receptor conhecem:
// sem o segredo não dá para produzir o carimbo certo, e mudar um único byte do corpo muda o
// carimbo inteiro. O "." separa o timestamp do corpo sem ambiguidade. hex.EncodeToString
// escreve os 32 bytes do resultado como 64 caracteres de 0-9a-f.
func Assinar(segredo string, t time.Time, corpo []byte) string {
	ts := strconv.FormatInt(t.Unix(), 10)
	mac := hmac.New(sha256.New, []byte(segredo))
	mac.Write([]byte(ts))
	mac.Write([]byte("."))
	mac.Write(corpo)
	return fmt.Sprintf("t=%s,v1=%s", ts, hex.EncodeToString(mac.Sum(nil)))
}

// </regiao assinar>

// <regiao gerar-envios>

// GerarEnvios monta os eventos de um pagamento já finalizado, aplicando o caos.
// É uma função pura (dado o mesmo sorteador, devolve o mesmo resultado) para que a demo do
// receptor de webhooks e os testes possam usá-la sem rede.
//
// Cada pagamento gera dois eventos: EM_PROCESSAMENTO (versão 2) e o status final (versão 3).
// A ordem dos sorteios importa para a reprodutibilidade: primeiro "fora de ordem" (uma vez
// por pagamento), depois, para cada evento, "assinatura inválida" e "duplicado".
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
		eventos[i].OcorridoEm = agora.Add(time.Duration(i) * time.Second) // o final 1 s depois
	}
	// Fora de ordem: o final chega antes do intermediário. Um receptor ingênuo que aplica
	// tudo o que chega terminaria em EM_PROCESSAMENTO; o campo Versao permite descartar o 2.
	if rnd.Float64() < caos.TaxaForaDeOrdem {
		eventos[0], eventos[1] = eventos[1], eventos[0]
	}
	var envios []Envio
	for _, e := range eventos {
		corpo, _ := json.Marshal(e) // não falha: Evento só tem campos serializáveis
		// Assina os bytes exatos que vão na rede. Assinar o struct e serializar de novo
		// depois poderia mudar espaços ou ordem de campos e invalidar a assinatura.
		env := Envio{Corpo: corpo, Assinatura: Assinar(segredo, agora, corpo)}
		if rnd.Float64() < caos.TaxaAssinaturaInvalida {
			// Formato certo, carimbo errado: só quem confere o HMAC percebe.
			env.Assinatura = Assinar("segredo-errado", agora, corpo)
		}
		envios = append(envios, env)
		if rnd.Float64() < caos.TaxaDuplicado {
			envios = append(envios, env) // a cópia é idêntica, inclusive id_evento e assinatura
		}
	}
	return envios
}

// </regiao gerar-envios>

// Emissor manda os webhooks por HTTP, com retry do lado do banco: se o receptor não
// responder 2xx, o banco tenta de novo (mais uma fonte de duplicatas).
type Emissor struct {
	url     string
	segredo string
	caos    CaosWebhook
	mu      sync.Mutex // protege rnd: *rand.Rand não pode ser usado por duas goroutines ao mesmo tempo
	rnd     *rand.Rand
	cliente *http.Client
	log     *slog.Logger
}

// NovoEmissor cria o emissor. O timeout de 5 s no cliente HTTP é a defesa do banco contra
// um receptor que trava: sem ele, a goroutine de entrega ficaria presa para sempre.
func NovoEmissor(url, segredo string, caos CaosWebhook, semente uint64, log *slog.Logger) *Emissor {
	return &Emissor{url: url, segredo: segredo, caos: caos, rnd: rand.New(rand.NewPCG(semente, 7)),
		cliente: &http.Client{Timeout: 5 * time.Second}, log: log}
}

// EmitirCiclo manda todos os eventos de um pagamento, em sequência. Roda na goroutine
// criada pelo handler (go s.avancar), então pagamentos diferentes são entregues em paralelo
// e seus eventos podem se intercalar no receptor.
func (e *Emissor) EmitirCiclo(p Pagamento) {
	e.mu.Lock()
	envios := GerarEnvios(p, e.segredo, e.caos, e.rnd, time.Now())
	e.mu.Unlock() // só o sorteio precisa da trava; a entrega, lenta, fica fora dela
	for _, env := range envios {
		time.Sleep(time.Duration(e.caos.AtrasoMs) * time.Millisecond)
		e.enviar(env)
	}
}

// enviar entrega um evento com até 3 tentativas e espera crescente (200, 400, 600 ms).
// Repete em erro de rede, 5xx e 429; desiste em 2xx (entregue) e nos outros 4xx (recusado
// de propósito: 401 de assinatura inválida não vai melhorar repetindo). Um detalhe que gera
// duplicatas: se o receptor gravou o evento mas a resposta se perdeu, o banco envia de novo.
// A assinatura é a mesma em todas as tentativas, com o timestamp da geração: um retry muito
// atrasado sairia da janela anti-replay do receptor.
func (e *Emissor) enviar(env Envio) {
	for tentativa := 1; tentativa <= 3; tentativa++ {
		// Um Request novo por tentativa: o corpo (um io.Reader) é consumido no envio.
		req, _ := http.NewRequest(http.MethodPost, e.url, bytes.NewReader(env.Corpo))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set(CabecalhoAssinatura, env.Assinatura)
		resp, err := e.cliente.Do(req)
		if err == nil {
			resp.Body.Close() // fechar o corpo devolve a conexão ao pool para ser reaproveitada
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

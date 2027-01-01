// processador.go é o miolo assíncrono do receptor: tudo o que acontece DEPOIS do 202.
//
//   - Inbox: lembra os ids de evento já aceitos, para a duplicata responder 200 sem reprocessar;
//   - Processador: uma fila de capacidade fixa (um channel do Go) consumida por N trabalhadores
//     (goroutines). Cada trabalhador consulta os Estados (estado.go), chama o Destino (o
//     efeito; em produção, DestinoAPI de api.go) com retry e, se der certo, aplica o status;
//   - fila de mensagens mortas (DLQ): onde fica o evento cujo efeito falhou de vez, até alguém
//     corrigir o problema e chamar Reprocessar (POST /admin/dlq/reprocessar, em http.go).
//
// O http.go chama Enfileirar; a demo e os testes chamam Esperar para saber quando acabou.
package receptor

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"
)

// <regiao inbox>

// Inbox registra os ids de evento já aceitos. É o par da outbox (exemplo 03): a outbox garante
// que o evento sai pelo menos uma vez; a inbox garante que ele é processado no máximo uma vez.
// Juntas dão o efeito de "exatamente uma vez" que nenhuma das duas dá sozinha.
//
// Em produção é uma tabela com chave primária no id do evento, gravada na MESMA transação do
// efeito (atualizar o pagamento). Aqui é um mapa em memória.
type Inbox interface {
	// Registrar devolve false se o id já foi visto.
	Registrar(idEvento string) bool
	// Esquecer remove o id (usado quando o evento vai para reprocessamento).
	Esquecer(idEvento string)
}

// </regiao inbox>

// InboxEmMemoria implementa Inbox com um mapa protegido por mutex. Em Go uma interface é
// satisfeita implicitamente: basta o tipo ter os métodos Registrar e Esquecer, sem "implements".
// Some ao reiniciar o processo: depois de um restart, um reenvio do banco passa de novo.
type InboxEmMemoria struct {
	mu     sync.Mutex
	vistos map[string]bool
}

// NovaInbox cria uma inbox vazia.
func NovaInbox() *InboxEmMemoria { return &InboxEmMemoria{vistos: map[string]bool{}} }

// Registrar marca o id como visto e diz se ele era novo. Checar e marcar acontecem sob o mesmo
// lock: se duas cópias do mesmo aviso chegarem ao mesmo tempo, só uma recebe true. Com um
// "if !visto" e um "visto = true" separados, as duas poderiam passar.
func (i *InboxEmMemoria) Registrar(id string) bool {
	i.mu.Lock()
	defer i.mu.Unlock()
	if i.vistos[id] {
		return false
	}
	i.vistos[id] = true
	return true
}

// Esquecer tira o id da inbox. O http.go usa quando a fila está cheia: o evento não foi
// aceito (respondemos 503), e o reenvio do banco precisa entrar como novo, não como duplicata.
func (i *InboxEmMemoria) Esquecer(id string) {
	i.mu.Lock()
	defer i.mu.Unlock()
	delete(i.vistos, id)
}

// Destino é o efeito de um evento aplicado: avisar a API de pagamentos, atualizar o ledger...
// Pode falhar, e é por isso que existe retry e DLQ.
//
// É um tipo função: qualquer func com essa assinatura serve. O serviço usa DestinoAPI (api.go);
// a demo e os testes passam funções de mentira que falham quando convém. O ctx carrega o
// prazo da tentativa: quem implementa deve desistir quando ele vencer.
type Destino func(ctx context.Context, ev Evento) error

// MensagemMorta é um evento que esgotou as tentativas (ou teve falha definitiva). Guarda o
// último erro e quantas tentativas foram gastas, para quem for investigar; as tags json
// são o formato de GET /admin/dlq.
type MensagemMorta struct {
	Evento     Evento    `json:"evento"`
	Erro       string    `json:"erro"`
	Tentativas int       `json:"tentativas"`
	Em         time.Time `json:"em"`
}

// Contadores para a demo e para /metrics.
//
// atomic.Int64 é um inteiro que várias goroutines podem somar ao mesmo tempo sem mutex.
// Atenção: Invalidos soma duas causas diferentes, assinatura recusada (em http.go) e
// transição impossível (em contar, abaixo). A demo imprime esse número como "recusados por
// assinatura/replay" porque, nela, não há transição impossível.
type Contadores struct {
	Aceitos, Duplicados, Obsoletos, Invalidos, Aplicados, Falhas, Recusados503 atomic.Int64
}

// <regiao processador>

// Processador consome a fila interna com um número fixo de trabalhadores.
//
// A fila tem capacidade limitada de propósito. Quando enche, o HTTP responde 503 e o banco
// tenta de novo mais tarde (todo banco faz retry de webhook). Isso é backpressure: o sistema
// avisa que está cheio em vez de aceitar tudo e cair sem memória, ou de responder 200 para um
// evento que nunca vai processar.
type Processador struct {
	fila        chan Evento // channel com buffer: até "capacidade" eventos esperando trabalhador
	estados     *Estados
	destino     Destino
	tentativas  int
	mu          sync.Mutex // protege só a lista de mortas
	mortas      []MensagemMorta
	Contadores  Contadores
	log         *slog.Logger
	trabalhando sync.WaitGroup // conta eventos enfileirados e ainda não terminados (para Esperar)
}

// NovoProcessador cria a fila e já põe os trabalhadores para rodar.
// capacidade é o tamanho da fila (o serviço usa 1000); trabalhadores, quantos eventos são
// processados em paralelo (8); tentativas, quantas vezes o efeito é tentado antes da DLQ (5).
func NovoProcessador(capacidade, trabalhadores, tentativas int, estados *Estados, destino Destino, log *slog.Logger) *Processador {
	p := &Processador{fila: make(chan Evento, capacidade), estados: estados, destino: destino, tentativas: tentativas, log: log}
	for range trabalhadores { // "range N" (Go 1.22+): repete N vezes
		go p.trabalhar() // go: roda a função numa goroutine, uma linha de execução leve e concorrente
	}
	return p
}

// Enfileirar tenta colocar o evento na fila sem bloquear.
func (p *Processador) Enfileirar(ev Evento) bool {
	// Conta ANTES de enviar: se contasse depois, um trabalhador rápido poderia terminar o
	// evento (Done) antes do Add, e o contador passaria por zero, liberando Esperar cedo demais.
	p.trabalhando.Add(1)
	// select com default: tenta enviar para o channel; se ele estiver cheio, em vez de esperar
	// uma vaga, cai no default na hora. É isso que permite responder 503 em microssegundos.
	select {
	case p.fila <- ev:
		return true
	default:
		p.trabalhando.Done() // não entrou: desfaz a contagem
		return false
	}
}

// trabalhar é o laço de cada trabalhador. "for ev := range p.fila" recebe eventos do channel
// um a um e dorme enquanto ele está vazio; como a fila nunca é fechada, o laço dura a vida
// do processo.
func (p *Processador) trabalhar() {
	for ev := range p.fila {
		p.processar(ev)
		p.trabalhando.Done()
	}
}

// processar leva um evento do início ao fim: checa se ainda vale, dispara o efeito com retry
// e só então grava o novo status. Se o efeito não acontecer, o status também não muda.
func (p *Processador) processar(ev Evento) {
	// Evento velho ou impossível: registra e para aqui, sem disparar efeito nenhum.
	// (Avaliar e Aplicar são dois passos separados, com o efeito no meio. Dois trabalhadores
	// com eventos do mesmo pagamento podem passar juntos por aqui; o Aplicar do final ainda
	// descarta o mais velho, mas os dois efeitos já foram disparados. Em produção isso se
	// resolve com uma trava por pagamento ou roteando cada pagamento para um só trabalhador.)
	if r, err := p.estados.Avaliar(ev); r != Aplicado {
		p.contar(r, err)
		return
	}
	var ultimoErro error
	tentativas := 0
	for tentativa := 1; tentativa <= p.tentativas; tentativa++ {
		tentativas = tentativa
		// Cada tentativa tem seu próprio prazo de 2 s. context.WithTimeout devolve um ctx que
		// "vence" sozinho e uma função cancelar, chamada logo depois para liberar o timer.
		ctx, cancelar := context.WithTimeout(context.Background(), 2*time.Second)
		ultimoErro = p.destino(ctx, ev)
		cancelar()
		// errors.Is procura ErrDefinitivo dentro da cadeia de erros (DestinoAPI o embrulha com
		// %w). Falha definitiva não melhora com o tempo: para de tentar na hora.
		if ultimoErro == nil || errors.Is(ultimoErro, ErrDefinitivo) {
			break
		}
		// Espera crescente entre tentativas: 10 ms, 40 ms, 90 ms, 160 ms... (tentativa² × 10 ms),
		// para dar tempo de o destino se recuperar. O trabalhador fica parado enquanto isso.
		time.Sleep(time.Duration(tentativa*tentativa) * 10 * time.Millisecond)
	}
	if ultimoErro != nil {
		// Esgotou: vai para a fila de mensagens mortas, com o erro, para alguém olhar.
		// O estado NÃO é aplicado, porque o efeito não aconteceu.
		p.Contadores.Falhas.Add(1)
		p.mu.Lock()
		p.mortas = append(p.mortas, MensagemMorta{Evento: ev, Erro: ultimoErro.Error(), Tentativas: tentativas, Em: time.Now()})
		p.mu.Unlock()
		return
	}
	// O efeito deu certo: agora sim o status muda. Aplicar checa a versão de novo porque,
	// durante o retry, outro trabalhador pode ter aplicado um evento mais novo.
	p.contar(p.estados.Aplicar(ev))
}

// contar soma o resultado no contador certo. Transição impossível também vai para o log como
// aviso: não é ruído de rede, é sinal de que o banco e nós discordamos sobre o pagamento.
func (p *Processador) contar(r Resultado, err error) {
	switch r {
	case Aplicado:
		p.Contadores.Aplicados.Add(1)
	case Obsoleto:
		p.Contadores.Obsoletos.Add(1)
	case Invalido:
		p.Contadores.Invalidos.Add(1)
		p.log.Warn("evento com transição inválida", "erro", err)
	}
}

// </regiao processador>

// Mortas devolve uma cópia da fila de mensagens mortas.
// append em um slice nil copia os elementos: quem recebe pode ler à vontade sem segurar o lock.
func (p *Processador) Mortas() []MensagemMorta {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]MensagemMorta(nil), p.mortas...)
}

// Reprocessar devolve as mensagens mortas para a fila (depois de o problema ser corrigido).
//
// O evento volta direto para a fila, sem passar pela Inbox: o id dele continua registrado lá
// (por isso um reenvio do banco, enquanto o evento estava na DLQ, recebeu 200 de duplicata).
// Devolve quantos foram reenfileirados; os que não couberem na fila voltam para a DLQ.
func (p *Processador) Reprocessar() int {
	// Tira a lista inteira sob o lock e solta o lock antes de enfileirar: um trabalhador que
	// falhar de novo vai precisar do mesmo lock para pôr o evento de volta nas mortas.
	p.mu.Lock()
	mortas := p.mortas
	p.mortas = nil
	p.mu.Unlock()
	n := 0
	for _, m := range mortas {
		if p.Enfileirar(m.Evento) {
			n++
		} else {
			p.mu.Lock()
			p.mortas = append(p.mortas, m)
			p.mu.Unlock()
		}
	}
	return n
}

// Esperar bloqueia até a fila esvaziar (para a demo e os testes).
// Espera o WaitGroup chegar a zero: todo evento enfileirado foi processado, aplicado ou morto.
func (p *Processador) Esperar() { p.trabalhando.Wait() }

// ErrFilaCheia é a mensagem do 503 em http.go, quando Enfileirar devolve false.
var ErrFilaCheia = errors.New("fila cheia")

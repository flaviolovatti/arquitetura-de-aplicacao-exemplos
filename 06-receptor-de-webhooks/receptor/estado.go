package receptor

import (
	"fmt"
	"sync"
	"time"
)

// Evento é o aviso que chega do banco (mesmo formato do simulador).
type Evento struct {
	IDEvento    string    `json:"id_evento"`
	Banco       string    `json:"banco"`
	PagamentoID string    `json:"pagamento_id"`
	Referencia  string    `json:"referencia"`
	Status      string    `json:"status"`
	Versao      int       `json:"versao"`
	OcorridoEm  time.Time `json:"ocorrido_em"`
}

// Resultado de aplicar um evento ao estado.
type Resultado int

const (
	Aplicado Resultado = iota
	Obsoleto           // versão menor ou igual à atual: chegou atrasado, é descartado
	Invalido           // transição impossível (ex.: sair de LIQUIDADO)
)

// transicoesPermitidas é a máquina de estados do pagamento do ponto de vista do banco.
var transicoesPermitidas = map[string][]string{
	"":                 {"RECEBIDO", "EM_PROCESSAMENTO", "LIQUIDADO", "REJEITADO"}, // primeiro evento pode ser qualquer um
	"RECEBIDO":         {"EM_PROCESSAMENTO", "LIQUIDADO", "REJEITADO"},
	"EM_PROCESSAMENTO": {"LIQUIDADO", "REJEITADO"},
	"LIQUIDADO":        {},
	"REJEITADO":        {},
}

type situacao struct {
	status string
	versao int
}

// <regiao estados>

// Estados guarda o status atual de cada pagamento e aplica eventos respeitando a versão.
// "O último que chegou" não é "o mais recente": se o LIQUIDADO (v3) chega antes do
// EM_PROCESSAMENTO (v2), aplicar na ordem de chegada faria o pagamento "voltar" para
// em processamento, e quem consulta acharia que ele ainda não liquidou.
type Estados struct {
	mu    sync.Mutex
	porID map[string]situacao
}

func NovosEstados() *Estados { return &Estados{porID: map[string]situacao{}} }

func (e *Estados) Aplicar(ev Evento) (Resultado, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	r, err := e.avaliar(ev)
	if r == Aplicado {
		e.porID[ev.PagamentoID] = situacao{status: ev.Status, versao: ev.Versao}
	}
	return r, err
}

// Avaliar diz o que Aplicar faria, sem mudar nada. O processador usa para não disparar
// efeitos (avisar a API de pagamentos) por causa de um evento velho.
func (e *Estados) Avaliar(ev Evento) (Resultado, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.avaliar(ev)
}

func (e *Estados) avaliar(ev Evento) (Resultado, error) {
	atual := e.porID[ev.PagamentoID]
	if ev.Versao <= atual.versao {
		return Obsoleto, nil
	}
	permitido := false
	for _, s := range transicoesPermitidas[atual.status] {
		if s == ev.Status {
			permitido = true
		}
	}
	if !permitido {
		return Invalido, fmt.Errorf("pagamento %s: transição %q -> %q não existe", ev.PagamentoID, atual.status, ev.Status)
	}
	return Aplicado, nil
}

// </regiao estados>

func (e *Estados) Status(pagamentoID string) string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.porID[pagamentoID].status
}

func (e *Estados) Todos() map[string]string {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make(map[string]string, len(e.porID))
	for k, v := range e.porID {
		out[k] = v.status
	}
	return out
}

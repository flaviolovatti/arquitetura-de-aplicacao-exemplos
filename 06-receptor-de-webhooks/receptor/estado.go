// estado.go guarda o status de cada pagamento do ponto de vista do receptor e decide se um
// evento muda esse status. É aqui que moram duas regras: a versão decide (um aviso atrasado
// não desfaz um mais novo) e a máquina de estados (um pagamento LIQUIDADO não volta atrás).
//
// Quem usa: o Processador (processador.go) chama Avaliar antes do efeito e Aplicar depois
// dele; o endpoint GET /admin/estados (http.go) lê Todos; a demo e os testes leem Status.
package receptor

import (
	"fmt"
	"sync"
	"time"
)

// Evento é o aviso que chega do banco (mesmo formato do simulador).
//
// As "tags" entre crases (`json:"id_evento"`) dizem ao encoding/json qual nome de campo usar
// no JSON. Os campos que importam aqui:
//   - IDEvento identifica o AVISO (ex.: "evt-aur-00017-v3"). Um reenvio do mesmo aviso tem o
//     mesmo id; é a chave da Inbox;
//   - PagamentoID identifica o PAGAMENTO no banco (ex.: "aur-00017"). Vários avisos falam do
//     mesmo pagamento; é a chave dos Estados;
//   - Referencia é o EndToEndId, a referência ponta a ponta que a API de pagamentos gerou;
//     é por ela que DestinoAPI encontra o pagamento do lado de lá;
//   - Versao cresce a cada mudança de status no banco. É ela, e não a hora de chegada, que
//     diz qual aviso é o mais recente.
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

// iota numera as constantes em sequência (0, 1, 2): Go não tem enum, e esta é a forma usual.
const (
	Aplicado Resultado = iota // o evento é novo e a transição existe: o status muda
	Obsoleto                  // versão menor ou igual à atual: chegou atrasado, é descartado
	Invalido                  // transição impossível (ex.: sair de LIQUIDADO)
)

// transicoesPermitidas é a máquina de estados do pagamento do ponto de vista do banco.
// Cada chave é o status atual; o valor, a lista de status para onde ele pode ir.
// LIQUIDADO e REJEITADO são finais (lista vazia): nada tira um pagamento deles.
// "Pular" etapas é permitido (de RECEBIDO direto para LIQUIDADO) porque um aviso
// intermediário pode ter se perdido ou ainda estar a caminho.
var transicoesPermitidas = map[string][]string{
	"":                 {"RECEBIDO", "EM_PROCESSAMENTO", "LIQUIDADO", "REJEITADO"}, // primeiro evento pode ser qualquer um
	"RECEBIDO":         {"EM_PROCESSAMENTO", "LIQUIDADO", "REJEITADO"},
	"EM_PROCESSAMENTO": {"LIQUIDADO", "REJEITADO"},
	"LIQUIDADO":        {},
	"REJEITADO":        {},
}

// situacao é o que guardamos por pagamento: o status e a versão que o trouxe.
// O valor zero (status "", versão 0) representa "nunca ouvimos falar dele", e por isso
// qualquer primeiro evento com versão >= 1 passa na checagem de versão.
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
	mu    sync.Mutex // vários trabalhadores (goroutines) leem e gravam o mapa ao mesmo tempo
	porID map[string]situacao
}

// NovosEstados cria o mapa vazio. Um mapa nil em Go aceita leitura mas entra em pânico na
// escrita, por isso o construtor.
func NovosEstados() *Estados { return &Estados{porID: map[string]situacao{}} }

// Aplicar avalia o evento e, se ele for Aplicado, grava o novo status e a nova versão.
// Avaliar e gravar acontecem sob o mesmo lock: entre a checagem e a escrita ninguém
// consegue enfiar outro evento do mesmo pagamento.
func (e *Estados) Aplicar(ev Evento) (Resultado, error) {
	e.mu.Lock()
	defer e.mu.Unlock() // defer: roda ao sair da função, em qualquer return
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

// avaliar é a regra em si; quem chama precisa estar segurando e.mu.
// A ordem das checagens importa: primeiro a versão, depois a transição. Assim um aviso
// atrasado (EM_PROCESSAMENTO v2 depois de LIQUIDADO v3) é só Obsoleto, descartado em
// silêncio, e não um Invalido que geraria alerta à toa.
func (e *Estados) avaliar(ev Evento) (Resultado, error) {
	atual := e.porID[ev.PagamentoID] // pagamento desconhecido devolve o valor zero: "" e 0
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

// Status devolve o status atual de um pagamento ("" se nunca recebemos aviso dele).
func (e *Estados) Status(pagamentoID string) string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.porID[pagamentoID].status
}

// Todos devolve uma cópia do mapa pagamento → status. É cópia, e não o mapa interno, para
// que quem lê (o endpoint /admin/estados, a demo) não corra contra os trabalhadores que
// continuam gravando.
func (e *Estados) Todos() map[string]string {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make(map[string]string, len(e.porID))
	for k, v := range e.porID {
		out[k] = v.status
	}
	return out
}

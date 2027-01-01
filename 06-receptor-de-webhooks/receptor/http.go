package receptor

import (
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"time"
)

// Receptor é o endpoint HTTP dos webhooks.
type Receptor struct {
	Segredos    []string
	Janela      time.Duration
	Inbox       Inbox
	Processador *Processador
	Agora       func() time.Time
	Log         *slog.Logger
}

func (rc *Receptor) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /webhooks", rc.receber)
	mux.HandleFunc("GET /admin/dlq", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(rc.Processador.Mortas())
	})
	mux.HandleFunc("POST /admin/dlq/reprocessar", func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprintf(w, `{"reenfileirados":%d}`, rc.Processador.Reprocessar())
	})
	mux.HandleFunc("GET /admin/estados", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(rc.Processador.estados.Todos())
	})
	mux.HandleFunc("GET /metrics", rc.metricas)
	return mux
}

// <regiao receber>

// receber faz o mínimo possível antes de responder: autentica, deduplica e enfileira. O banco
// tem timeout curto para webhooks (muitos usam 5 a 10 s); processar tudo aqui dentro faria o
// banco desistir, reenviar, e gerar ainda mais duplicatas.
func (rc *Receptor) receber(w http.ResponseWriter, r *http.Request) {
	corpo, err := io.ReadAll(io.LimitReader(r.Body, 64<<10)) // limite de tamanho: ninguém manda 1 GB para cá
	if err != nil {
		http.Error(w, "corpo ilegível", http.StatusBadRequest)
		return
	}
	if err := VerificarAssinatura(r.Header.Get("X-Assinatura"), corpo, rc.Segredos, rc.Agora(), rc.Janela); err != nil {
		rc.Processador.Contadores.Invalidos.Add(1)
		// 401 é resposta definitiva: o banco não deve insistir com a mesma assinatura.
		http.Error(w, err.Error(), http.StatusUnauthorized)
		return
	}
	var ev Evento
	if err := json.Unmarshal(corpo, &ev); err != nil || ev.IDEvento == "" {
		http.Error(w, "evento inválido", http.StatusBadRequest)
		return
	}
	if !rc.Inbox.Registrar(ev.IDEvento) {
		// Duplicata: responde SUCESSO. Responder erro faria o banco reenviar para sempre.
		rc.Processador.Contadores.Duplicados.Add(1)
		w.WriteHeader(http.StatusOK)
		return
	}
	if !rc.Processador.Enfileirar(ev) {
		rc.Inbox.Esquecer(ev.IDEvento) // não foi aceito: quando o banco reenviar, tem que entrar
		rc.Processador.Contadores.Recusados503.Add(1)
		w.Header().Set("Retry-After", "5")
		http.Error(w, ErrFilaCheia.Error(), http.StatusServiceUnavailable)
		return
	}
	rc.Processador.Contadores.Aceitos.Add(1)
	w.WriteHeader(http.StatusAccepted)
}

// </regiao receber>

func (rc *Receptor) metricas(w http.ResponseWriter, _ *http.Request) {
	c := &rc.Processador.Contadores
	for nome, v := range map[string]int64{
		"aceitos": c.Aceitos.Load(), "duplicados": c.Duplicados.Load(), "obsoletos": c.Obsoletos.Load(),
		"invalidos": c.Invalidos.Load(), "aplicados": c.Aplicados.Load(), "falhas": c.Falhas.Load(), "recusados_503": c.Recusados503.Load(),
	} {
		fmt.Fprintf(w, "webhooks_total{resultado=%q} %d\n", nome, v)
	}
}

// ================================================================ a versão "antes"

// <regiao ingenuo>

// ReceptorIngenuo é o webhook como muita gente escreve na primeira vez: confia no corpo,
// processa tudo na hora e grava o último status que chegou.
type ReceptorIngenuo struct {
	Status      map[string]string
	Processados int
	Destino     Destino
	mu          chan struct{}
}

func NovoReceptorIngenuo(destino Destino) *ReceptorIngenuo {
	return &ReceptorIngenuo{Status: map[string]string{}, Destino: destino, mu: make(chan struct{}, 1)}
}

func (ri *ReceptorIngenuo) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var ev Evento
	if err := json.NewDecoder(r.Body).Decode(&ev); err != nil { // sem assinatura: qualquer um pode mandar
		http.Error(w, "inválido", http.StatusBadRequest)
		return
	}
	if err := ri.Destino(r.Context(), ev); err != nil { // processa dentro da requisição
		http.Error(w, "falhou", http.StatusInternalServerError) // o banco vai reenviar... e processar de novo
		return
	}
	ri.mu <- struct{}{}
	ri.Status[ev.PagamentoID] = ev.Status // o último que chegou vence, mesmo sendo mais velho
	ri.Processados++                      // duplicatas processadas de novo
	<-ri.mu
	w.WriteHeader(http.StatusOK)
}

// </regiao ingenuo>

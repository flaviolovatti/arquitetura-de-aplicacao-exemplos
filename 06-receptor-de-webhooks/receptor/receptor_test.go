package receptor

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos/00-bancos-simulados/simulador"
)

const segredo = "s3"

func TestAssinatura(t *testing.T) {
	agora := time.Unix(1_800_000_000, 0)
	corpo := []byte(`{"id_evento":"e1"}`)
	valida := simulador.Assinar(segredo, agora, corpo)

	casos := []struct {
		nome      string
		cabecalho string
		corpo     []byte
		segredos  []string
		quando    time.Time
		esperado  error
	}{
		{"válida", valida, corpo, []string{segredo}, agora, nil},
		{"aceita o segredo antigo durante a rotação", valida, corpo, []string{"novo", segredo}, agora, nil},
		{"corpo alterado", valida, []byte(`{"id_evento":"e2"}`), []string{segredo}, agora, ErrAssinaturaInvalida},
		{"segredo errado", valida, corpo, []string{"outro"}, agora, ErrAssinaturaInvalida},
		{"replay uma hora depois", valida, corpo, []string{segredo}, agora.Add(time.Hour), ErrForaDaJanela},
		{"cabeçalho quebrado", "v1=zz", corpo, []string{segredo}, agora, ErrAssinaturaAusente},
	}
	for _, c := range casos {
		t.Run(c.nome, func(t *testing.T) {
			if err := VerificarAssinatura(c.cabecalho, c.corpo, c.segredos, c.quando, 5*time.Minute); !errors.Is(err, c.esperado) {
				t.Fatalf("esperava %v, veio %v", c.esperado, err)
			}
		})
	}
}

func TestEstadosIgnoramEventoAtrasado(t *testing.T) {
	e := NovosEstados()
	if r, _ := e.Aplicar(Evento{PagamentoID: "p", Status: "LIQUIDADO", Versao: 3}); r != Aplicado {
		t.Fatal("v3 deveria ser aplicada")
	}
	if r, _ := e.Aplicar(Evento{PagamentoID: "p", Status: "EM_PROCESSAMENTO", Versao: 2}); r != Obsoleto {
		t.Fatal("v2 depois da v3 deveria ser obsoleta")
	}
	if r, _ := e.Aplicar(Evento{PagamentoID: "p", Status: "REJEITADO", Versao: 4}); r != Invalido {
		t.Fatal("sair de LIQUIDADO não é permitido")
	}
	if e.Status("p") != "LIQUIDADO" {
		t.Fatal(e.Status("p"))
	}
}

func TestTempestadeTerminaNoEstadoCerto(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	estados := NovosEstados()
	proc := NovoProcessador(500, 4, 3, estados, func(context.Context, Evento) error { return nil }, log)
	rc := &Receptor{Segredos: []string{segredo}, Janela: time.Minute, Inbox: NovaInbox(), Processador: proc, Agora: time.Now, Log: log}
	srv := httptest.NewServer(rc.Handler())
	defer srv.Close()

	rnd := rand.New(rand.NewPCG(3, 3))
	for i := range 50 {
		p := simulador.Pagamento{ID: string(rune('a'+i%26)) + string(rune('A'+i/26)), Status: simulador.StatusLiquidado}
		for _, env := range simulador.GerarEnvios(p, segredo, simulador.CaosWebhook{TaxaDuplicado: 0.5, TaxaForaDeOrdem: 0.5}, rnd, time.Now()) {
			req, _ := http.NewRequest(http.MethodPost, srv.URL+"/webhooks", bytes.NewReader(env.Corpo))
			req.Header.Set("X-Assinatura", env.Assinatura)
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			resp.Body.Close()
		}
	}
	proc.Esperar()
	for id, st := range estados.Todos() {
		if st != simulador.StatusLiquidado {
			t.Fatalf("%s terminou em %s", id, st)
		}
	}
	if proc.Contadores.Duplicados.Load() == 0 {
		t.Fatal("o caos deveria ter gerado duplicatas")
	}
}

func TestFalhaPersistenteVaiParaDLQESaiDepois(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	quebrado := true
	proc := NovoProcessador(10, 1, 2, NovosEstados(), func(context.Context, Evento) error {
		if quebrado {
			return errors.New("fora do ar")
		}
		return nil
	}, log)
	proc.Enfileirar(Evento{IDEvento: "e", PagamentoID: "p", Status: "LIQUIDADO", Versao: 3})
	proc.Esperar()
	if len(proc.Mortas()) != 1 {
		t.Fatal("esperava 1 mensagem morta")
	}
	quebrado = false
	proc.Reprocessar()
	proc.Esperar()
	if len(proc.Mortas()) != 0 || proc.estados.Status("p") != "LIQUIDADO" {
		t.Fatal("o reprocessamento deveria ter aplicado o evento")
	}
}

// Package receptor recebe os webhooks de status dos bancos e os transforma em mudanças de
// estado confiáveis: autêntico (assinatura), uma vez só (inbox), na ordem certa (versão),
// sem perder nada quando o processamento falha (retry e fila de mensagens mortas).
package receptor

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strconv"
	"strings"
	"time"
)

var (
	ErrAssinaturaAusente  = errors.New("cabeçalho de assinatura ausente ou malformado")
	ErrAssinaturaInvalida = errors.New("assinatura não confere")
	ErrForaDaJanela       = errors.New("timestamp fora da janela aceita (possível replay)")
)

// <regiao verificar-assinatura>

// VerificarAssinatura confere o cabeçalho "t=<unix>,v1=<hex>" contra o corpo recebido.
//
// Três detalhes que costumam ficar de fora:
//   - o HMAC é calculado sobre o corpo CRU, byte a byte. Decodificar o JSON e serializar de
//     novo muda espaços e ordem de campos, e a assinatura deixa de bater;
//   - a comparação usa hmac.Equal (tempo constante). Um "==" comum responde mais rápido
//     quando o primeiro byte já difere, e isso vaza informação para quem tenta adivinhar;
//   - aceita mais de um segredo, para a rotação: durante a troca, o banco pode assinar com o
//     novo e você ainda precisa aceitar o antigo por algumas horas.
func VerificarAssinatura(cabecalho string, corpo []byte, segredos []string, agora time.Time, janela time.Duration) error {
	var ts, v1 string
	for _, parte := range strings.Split(cabecalho, ",") {
		chave, valor, _ := strings.Cut(strings.TrimSpace(parte), "=")
		switch chave {
		case "t":
			ts = valor
		case "v1":
			v1 = valor
		}
	}
	segundos, err := strconv.ParseInt(ts, 10, 64)
	if err != nil || v1 == "" {
		return ErrAssinaturaAusente
	}
	recebida, err := hex.DecodeString(v1)
	if err != nil {
		return ErrAssinaturaAusente
	}
	// Confere a assinatura antes da janela: um timestamp só é confiável depois de autenticado.
	valida := false
	for _, s := range segredos {
		mac := hmac.New(sha256.New, []byte(s))
		mac.Write([]byte(ts))
		mac.Write([]byte("."))
		mac.Write(corpo)
		if hmac.Equal(mac.Sum(nil), recebida) {
			valida = true
			break
		}
	}
	if !valida {
		return ErrAssinaturaInvalida
	}
	if d := agora.Sub(time.Unix(segundos, 0)); d > janela || d < -janela {
		return ErrForaDaJanela
	}
	return nil
}

// </regiao verificar-assinatura>

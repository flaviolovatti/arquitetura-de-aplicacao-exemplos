// Package receptor recebe os webhooks de status dos bancos e os transforma em mudanças de
// estado confiáveis: autêntico (assinatura), uma vez só (inbox), na ordem certa (versão),
// sem perder nada quando o processamento falha (retry e fila de mensagens mortas).
//
// Como os arquivos se ligam, na ordem em que um aviso passa por eles:
//   - http.go: a porta de entrada (POST /webhooks). Lê o corpo, chama VerificarAssinatura,
//     registra o id na Inbox e entrega o evento ao Processador. Tem também a versão
//     ingênua, para comparar;
//   - assinatura.go (este arquivo): prova que o aviso veio do banco e é recente (HMAC +
//     janela de tempo);
//   - processador.go: a Inbox, a fila limitada com trabalhadores, o retry do efeito e a
//     fila de mensagens mortas (DLQ);
//   - estado.go: o Evento, a máquina de estados e a regra "a versão decide, não a chegada";
//   - api.go: o efeito de verdade, DestinoAPI, que avisa a API de pagamentos (exemplo 03).
//
// Quem assina os avisos é o simulador de bancos do exemplo 00 (simulador.Assinar). O formato
// do cabeçalho está na seção 4.6 da ESPECIFICACAO.md.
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

// Os três motivos de recusa da assinatura. São erros sentinela (variáveis fixas) para que
// quem chama, e os testes, comparem com errors.Is em vez de comparar o texto da mensagem.
// Em http.go os três viram 401: para o banco, todos querem dizer "não vou aceitar isto".
var (
	// ErrAssinaturaAusente: o cabeçalho não existe ou não tem o formato t=...,v1=...
	ErrAssinaturaAusente = errors.New("cabeçalho de assinatura ausente ou malformado")
	// ErrAssinaturaInvalida: o HMAC não bate com nenhum segredo aceito (forjado ou corpo alterado).
	ErrAssinaturaInvalida = errors.New("assinatura não confere")
	// ErrForaDaJanela: a assinatura é autêntica, mas velha (ou do futuro) demais: provável replay.
	ErrForaDaJanela = errors.New("timestamp fora da janela aceita (possível replay)")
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
	// Lê "t=1800000000,v1=ab12..." como pares chave=valor. strings.Cut divide no primeiro "=";
	// partes desconhecidas (um futuro "v2=", por exemplo) são ignoradas sem erro.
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
	recebida, err := hex.DecodeString(v1) // o banco manda os 32 bytes do HMAC em hexadecimal
	if err != nil {
		return ErrAssinaturaAusente
	}
	// Confere a assinatura antes da janela: um timestamp só é confiável depois de autenticado.
	// O texto assinado é t + "." + corpo. Como o t entra no HMAC, quem capturou um aviso não
	// consegue trocar o t velho por um novo sem invalidar a assinatura.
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
	// Janela simétrica: recusa avisos velhos demais (replay de uma captura) e também do futuro
	// demais (relógio adiantado). Com janela de 5 min, um aviso assinado às 17:00:00 é aceito
	// até 17:05:00; reenviado às 18:00, recebe ErrForaDaJanela.
	if d := agora.Sub(time.Unix(segundos, 0)); d > janela || d < -janela {
		return ErrForaDaJanela
	}
	return nil
}

// </regiao verificar-assinatura>

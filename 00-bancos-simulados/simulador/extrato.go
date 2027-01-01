// O extrato de fim de dia: a lista oficial, do ponto de vista do banco, de tudo o que
// entrou e saiu de uma conta num dia. A reconciliação (07) compara este arquivo com o
// ledger (05) para achar o que escapou dos outros mecanismos: pagamento que o banco fez e
// nós não registramos, registro nosso que o banco não fez e cobranças que ninguém pediu.
//
// O formato é ISO 20022, a família de mensagens XML padronizada para o sistema financeiro;
// camt.053 é a mensagem de extrato ("cash management", número 053). O contrato está na
// seção 4.8 da ESPECIFICACAO.md.
package simulador

import (
	"fmt"
	"net/http"
	"strings"
	"time"
)

// GerarCamt053 escreve o extrato do dia no formato ISO 20022 camt.053 (BankToCustomerStatement).
// É um subconjunto do padrão, só com os campos que a reconciliação usa. O padrão completo tem
// centenas de elementos; o importante é saber que o EndToEndId é o fio que liga o pagamento
// que você pediu à linha que aparece no extrato.
//
// O banco acrescenta uma tarifa que ninguém pediu, sem EndToEndId, porque é isso que
// acontece na vida real e é uma das divergências que a reconciliação precisa explicar.
//
// O XML é escrito à mão, com fmt, em vez de encoding/xml com structs: fica mais fácil de
// ler o formato no código. A contrapartida é que nada é escapado, o que basta aqui porque
// ids e destinos do simulador não têm <, > nem &.
func GerarCamt053(banco, conta string, dia time.Time, pagamentos []Pagamento, tarifaCentavos int64) []byte {
	var b strings.Builder // strings.Builder: junta texto aos pedaços sem recriar a string a cada vez
	// Go formata datas por exemplo, não por códigos: "2006-01-02" é a data de referência
	// (2 de janeiro de 2006) escrita no formato desejado, aqui AAAA-MM-DD.
	data := dia.Format("2006-01-02")
	b.WriteString(`<?xml version="1.0" encoding="UTF-8"?>` + "\n")
	b.WriteString(`<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.08">` + "\n")
	b.WriteString("  <BkToCstmrStmt>\n")
	fmt.Fprintf(&b, "    <GrpHdr><MsgId>%s-%s</MsgId><CreDtTm>%sT23:59:00Z</CreDtTm></GrpHdr>\n", banco, data, data)
	b.WriteString("    <Stmt>\n")
	fmt.Fprintf(&b, "      <Id>%s-%s-%s</Id>\n", banco, conta, data)
	fmt.Fprintf(&b, "      <Acct><Id><Othr><Id>%s</Id></Othr></Id></Acct>\n", conta)
	// Só entram os pagamentos LIQUIDADOS daquela conta criados naquele dia (em UTC).
	// Rejeitados não entram porque o dinheiro nunca saiu. Repare que o filtro não olha o
	// banco: funciona porque os nomes de conta não se repetem entre os bancos.
	for _, p := range pagamentos {
		if p.Conta != conta || p.Status != StatusLiquidado || p.CriadoEm.Format("2006-01-02") != data {
			continue
		}
		escreverLinha(&b, p.Centavos, "DBIT", data, p.ID, p.Referencia, "PAGAMENTO "+p.Destino)
	}
	// A tarifa é um débito do próprio banco: tem NtryRef, mas não tem EndToEndId, porque
	// nenhum sistema nosso pediu. A reconciliação precisa classificá-la à parte.
	if tarifaCentavos > 0 {
		escreverLinha(&b, tarifaCentavos, "DBIT", data, "TAR-"+data, "", "TARIFA DE MANUTENCAO")
	}
	b.WriteString("    </Stmt>\n  </BkToCstmrStmt>\n</Document>\n")
	return []byte(b.String())
}

// escreverLinha escreve um lançamento (Ntry, "entry"). Os elementos usados:
//   - NtryRef: a referência do lançamento no banco (aqui, o id do pagamento).
//   - Amt Ccy="BRL": o valor SEMPRE positivo, com ponto decimal; a moeda vai no atributo.
//   - CdtDbtInd: CRDT (entrou dinheiro) ou DBIT (saiu); é ele que dá o sinal do valor.
//   - Sts/Cd BOOK: lançamento efetivado (booked), não pendente.
//   - BookgDt: data contábil do lançamento.
//   - NtryDtls/TxDtls/Refs/EndToEndId: a referência de ponta a ponta, quando existe.
//   - AddtlNtryInf: texto livre, o que aparece no extrato impresso.
func escreverLinha(b *strings.Builder, centavos int64, sinal, data, ref, e2e, info string) {
	b.WriteString("      <Ntry>\n")
	fmt.Fprintf(b, "        <NtryRef>%s</NtryRef>\n", ref)
	fmt.Fprintf(b, "        <Amt Ccy=\"BRL\">%s</Amt>\n", FormatarPonto(centavos))
	fmt.Fprintf(b, "        <CdtDbtInd>%s</CdtDbtInd>\n", sinal)
	b.WriteString("        <Sts><Cd>BOOK</Cd></Sts>\n")
	fmt.Fprintf(b, "        <BookgDt><Dt>%s</Dt></BookgDt>\n", data)
	if e2e != "" {
		fmt.Fprintf(b, "        <NtryDtls><TxDtls><Refs><EndToEndId>%s</EndToEndId></Refs></TxDtls></NtryDtls>\n", e2e)
	}
	fmt.Fprintf(b, "        <AddtlNtryInf>%s</AddtlNtryInf>\n", info)
	b.WriteString("      </Ntry>\n")
}

// extrato atende GET /{banco}/extratos/{data}?conta=... com a tarifa fixa de R$ 12,90.
// O banco e a conta não são validados: um banco ou conta inexistente devolve um extrato
// só com a tarifa.
func (s *Servidor) extrato(w http.ResponseWriter, r *http.Request) {
	banco := r.PathValue("banco")
	dia, err := time.Parse("2006-01-02", r.PathValue("data"))
	if err != nil {
		http.Error(w, "data deve ser AAAA-MM-DD", http.StatusBadRequest)
		return
	}
	conta := r.URL.Query().Get("conta")
	w.Header().Set("Content-Type", "application/xml")
	_, _ = w.Write(GerarCamt053(banco, conta, dia, s.Pagamentos(), 1_290))
}

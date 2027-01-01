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
func GerarCamt053(banco, conta string, dia time.Time, pagamentos []Pagamento, tarifaCentavos int64) []byte {
	var b strings.Builder
	data := dia.Format("2006-01-02")
	b.WriteString(`<?xml version="1.0" encoding="UTF-8"?>` + "\n")
	b.WriteString(`<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.08">` + "\n")
	b.WriteString("  <BkToCstmrStmt>\n")
	fmt.Fprintf(&b, "    <GrpHdr><MsgId>%s-%s</MsgId><CreDtTm>%sT23:59:00Z</CreDtTm></GrpHdr>\n", banco, data, data)
	b.WriteString("    <Stmt>\n")
	fmt.Fprintf(&b, "      <Id>%s-%s-%s</Id>\n", banco, conta, data)
	fmt.Fprintf(&b, "      <Acct><Id><Othr><Id>%s</Id></Othr></Id></Acct>\n", conta)
	for _, p := range pagamentos {
		if p.Conta != conta || p.Status != StatusLiquidado || p.CriadoEm.Format("2006-01-02") != data {
			continue
		}
		escreverLinha(&b, p.Centavos, "DBIT", data, p.ID, p.Referencia, "PAGAMENTO "+p.Destino)
	}
	if tarifaCentavos > 0 {
		escreverLinha(&b, tarifaCentavos, "DBIT", data, "TAR-"+data, "", "TARIFA DE MANUTENCAO")
	}
	b.WriteString("    </Stmt>\n  </BkToCstmrStmt>\n</Document>\n")
	return []byte(b.String())
}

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

// extrato atende GET /{banco}/extratos/{data}?conta=...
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

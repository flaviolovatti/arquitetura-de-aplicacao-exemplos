//! Um lançamento que o banco ainda não contabilizou não pode conciliar.
//!
//! No camt.053, cada `Ntry` traz um status (`Sts`): `BOOK` é contabilizado, o dinheiro já
//! entrou ou saiu; `PDNG` é pendente, o banco registrou a intenção mas ainda pode desfazer
//! (falta de saldo, bloqueio, estorno antes do fim do processamento). Conciliar um pendente com
//! o ledger diria "pago" para um pagamento que talvez nunca aconteça.

use reconciliacao::camt053;
use reconciliacao::conciliar::{Resultado, conciliar};
use reconciliacao::ledger_csv::LinhaDoLedger;

/// Um extrato com uma única entrada de -R$ 80,00 e EndToEndId E2EPG5, com o `Sts` dado.
fn extrato_com_status(sts: &str) -> String {
    format!(
        "<Document><Stmt><Ntry><NtryRef>aur-00107</NtryRef><Amt Ccy=\"BRL\">80.00</Amt><CdtDbtInd>DBIT</CdtDbtInd>\
         {sts}<BookgDt><Dt>2027-01-04</Dt></BookgDt><NtryDtls><TxDtls><Refs><EndToEndId>E2EPG5</EndToEndId></Refs></TxDtls>\
         </NtryDtls><AddtlNtryInf>PAGAMENTO MERCADO</AddtlNtryInf></Ntry></Stmt></Document>"
    )
}

// Prova que uma entrada PDNG, com valor e referência iguais aos de um lançamento do ledger,
// não vira par conciliado, nos dois formatos de `Sts` (texto direto, das versões antigas do
// camt.053, e `<Cd>` dentro dele, das mais novas). A entrada aparece como pendente no banco e o
// lançamento do ledger continua sem par: quem investiga vê os dois lados do mesmo pagamento.
#[test]
fn lancamento_pendente_no_banco_nao_concilia() {
    for sts in ["<Sts>PDNG</Sts>", "<Sts><Cd>PDNG</Cd></Sts>"] {
        let mut banco = Vec::new();
        camt053::ler(extrato_com_status(sts).as_bytes(), |l| banco.push(l)).expect("xml válido");
        let ledger =
            vec![LinhaDoLedger { data: "2027-01-04".into(), referencia: "E2EPG5".into(), descricao: "pagamento mercado".into(), valor_centavos: -8000 }];

        let r = conciliar(banco, ledger);
        assert!(!r.iter().any(|x| matches!(x, Resultado::Conciliado { .. })), "{sts}: pendente conciliou: {r:?}");
        assert!(r.iter().any(|x| matches!(x, Resultado::NaoContabilizadoNoBanco(b) if b.status == "PDNG" && b.ntry_ref == "aur-00107")), "{sts}: {r:?}");
        assert!(r.iter().any(|x| matches!(x, Resultado::SoNoLedger(l) if l.referencia == "E2EPG5")), "{sts}: {r:?}");
        assert_eq!(r.len(), 2);
    }
}

//! Teste de ponta a ponta com os arquivos de dados/: cada tipo de divergência aparece uma vez.

use reconciliacao::conciliar::{Resultado, conciliar};
use reconciliacao::{camt053, ledger_csv};
use std::fs::File;
use std::io::BufReader;

#[test]
fn os_arquivos_de_exemplo_tem_cinco_pares_e_tres_pendencias() {
    let dir = env!("CARGO_MANIFEST_DIR");
    let mut banco = Vec::new();
    let extrato = File::open(format!("{dir}/dados/extrato-aurora-2027-01-04.xml")).expect("extrato");
    camt053::ler(BufReader::new(extrato), |l| banco.push(l)).expect("xml");
    let ledger = ledger_csv::ler(BufReader::new(File::open(format!("{dir}/dados/ledger-aurora-2027-01-04.csv")).expect("csv"))).expect("csv");

    let r = conciliar(banco, ledger);
    let conciliados = r.iter().filter(|x| matches!(x, Resultado::Conciliado { .. })).count();
    assert_eq!(conciliados, 5);
    assert_eq!(r.iter().filter(|x| matches!(x, Resultado::DivergenciaDeValor { .. })).count(), 1);
    assert_eq!(r.iter().filter(|x| matches!(x, Resultado::SoNoBanco(_))).count(), 1);
    assert_eq!(r.iter().filter(|x| matches!(x, Resultado::SoNoLedger(_))).count(), 1);
}

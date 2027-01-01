//! Teste de ponta a ponta com os arquivos de dados/: cada tipo de divergência aparece uma vez.
//!
//! Arquivos em tests/ são testes de integração: cada um é compilado como um crate à parte, que
//! só enxerga o que a biblioteca `reconciliacao` exporta com `pub`, como faria um usuário dela.
//! Aqui o caminho é o mesmo do main.rs: ler o XML, ler o CSV, conciliar.

use reconciliacao::conciliar::{Resultado, conciliar};
use reconciliacao::{camt053, ledger_csv};
use std::fs::File;
use std::io::BufReader;

// Prova que os arquivos de exemplo produzem o resultado que a página descreve: 5 conciliados
// (3 exatos, 1 tolerante, 1 em lote) e exatamente uma pendência de cada tipo. Se alguém mudar
// o algoritmo ou os dados e uma linha trocar de categoria, uma das contagens muda e o teste
// falha. Conta com `filter` + `count` e testa a forma de cada resultado com `matches!`.
// `expect("...")` para o teste com essa mensagem se o Result for Err (arquivo ausente etc.).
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

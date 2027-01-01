//! Linha de comando da reconciliação.
//!
//!     cargo run -p reconciliacao                          # usa os arquivos de dados/
//!     cargo run -p reconciliacao -- extrato.xml ledger.csv
//!     cargo run -p reconciliacao -- --falhar-se-divergir  # código de saída 2 se houver pendências (para jobs agendados)
//!     cargo run -p reconciliacao --release -- --gerar 500000 > /tmp/grande.xml   # extrato grande para medir o streaming

use reconciliacao::conciliar::{Etapa, Resultado, conciliar};
use reconciliacao::{camt053, ledger_csv, reais};
use std::fs::File;
use std::io::{BufReader, Write};
use std::process::ExitCode;
use std::time::Instant;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if let Some(i) = args.iter().position(|a| a == "--gerar") {
        let n = args.get(i + 1).and_then(|s| s.parse().ok()).unwrap_or(100_000);
        gerar(n);
        return ExitCode::SUCCESS;
    }
    let falhar = args.iter().any(|a| a == "--falhar-se-divergir");
    let arquivos: Vec<&String> = args.iter().filter(|a| !a.starts_with("--")).collect();
    let dir = env!("CARGO_MANIFEST_DIR");
    let extrato = arquivos.first().map(|s| s.to_string()).unwrap_or(format!("{dir}/dados/extrato-aurora-2027-01-04.xml"));
    let ledger = arquivos.get(1).map(|s| s.to_string()).unwrap_or(format!("{dir}/dados/ledger-aurora-2027-01-04.csv"));

    match executar(&extrato, &ledger) {
        Ok(pendencias) if pendencias > 0 && falhar => ExitCode::from(2),
        Ok(_) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("erro: {e}");
            ExitCode::FAILURE
        }
    }
}

fn executar(caminho_extrato: &str, caminho_ledger: &str) -> Result<usize, Box<dyn std::error::Error>> {
    let inicio = Instant::now();
    let mut banco = Vec::new();
    let lidas = camt053::ler(BufReader::new(File::open(caminho_extrato)?), |l| banco.push(l))?;
    let ledger = ledger_csv::ler(BufReader::new(File::open(caminho_ledger)?))?;
    let total_ledger = ledger.len();
    let resultados = conciliar(banco, ledger);

    println!("Reconciliação: {lidas} linhas do extrato x {total_ledger} do ledger ({} ms)\n", inicio.elapsed().as_millis());
    let mut pendencias = 0;
    for r in &resultados {
        match r {
            Resultado::Conciliado { etapa, banco, ledger } => {
                let refs: Vec<&str> = ledger.iter().map(|l| l.referencia.as_str()).collect();
                let rotulo = match etapa {
                    Etapa::Exata => "ok exato      ",
                    Etapa::Tolerante => "ok tolerante  ",
                    Etapa::MuitosParaUm => "ok em lote    ",
                };
                println!("  {rotulo} {:>13}  banco {:<15} <-> ledger {}", reais(banco.valor_centavos), banco.ntry_ref, refs.join(" + "));
            }
            Resultado::DivergenciaDeValor { banco, ledger } => {
                pendencias += 1;
                println!("  DIVERGÊNCIA   {:>13}  {} no banco, {} no ledger (diferença {})", ledger.referencia, reais(banco.valor_centavos),
                    reais(ledger.valor_centavos), reais(banco.valor_centavos - ledger.valor_centavos));
            }
            Resultado::SoNoBanco(b) => {
                pendencias += 1;
                println!("  SÓ NO BANCO   {:>13}  {} \"{}\"", reais(b.valor_centavos), b.ntry_ref, b.informacao);
            }
            Resultado::SoNoLedger(l) => {
                pendencias += 1;
                println!("  SÓ NO LEDGER  {:>13}  {} \"{}\" (ainda não liquidou?)", reais(l.valor_centavos), l.referencia, l.descricao);
            }
        }
    }
    let conciliados = resultados.len() - pendencias;
    println!("\n{conciliados} conciliados, {pendencias} pendências para investigar.");
    Ok(pendencias)
}

/// Escreve um extrato sintético grande, para ver o leitor em streaming com memória constante.
fn gerar(n: usize) {
    let saida = std::io::stdout();
    let mut w = std::io::BufWriter::new(saida.lock());
    let _ = writeln!(w, "<Document><BkToCstmrStmt><Stmt>");
    for i in 0..n {
        let _ = writeln!(w, "<Ntry><NtryRef>n{i}</NtryRef><Amt Ccy=\"BRL\">{}.{:02}</Amt><CdtDbtInd>DBIT</CdtDbtInd>\
            <BookgDt><Dt>2027-01-04</Dt></BookgDt><NtryDtls><TxDtls><Refs><EndToEndId>E2E{i}</EndToEndId></Refs></TxDtls></NtryDtls></Ntry>",
            (i % 900) + 1, i % 100);
    }
    let _ = writeln!(w, "</Stmt></BkToCstmrStmt></Document>");
}

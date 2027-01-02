//! Linha de comando da reconciliação.
//!
//! É o único arquivo que sabe de arquivos em disco, argumentos e formato do relatório: lê o
//! extrato com `camt053::ler`, o ledger com `ledger_csv::ler`, chama `conciliar` e imprime uma
//! linha por resultado. Com `--gerar N`, em vez disso, escreve um extrato sintético grande.
//! A saída com os arquivos de dados/ é a que aparece na página docs/07-reconciliacao.html.
//!
//! Formas de rodar:
//!
//!     cargo run -p reconciliacao                          # usa os arquivos de dados/
//!     cargo run -p reconciliacao -- extrato.xml ledger.csv
//!     cargo run -p reconciliacao -- --falhar-se-divergir  # código de saída 2 se houver pendências (para jobs agendados)
//!     cargo run -p reconciliacao --release -- --gerar 500000 > /tmp/grande.xml   # extrato grande para medir o streaming

use reconciliacao::conciliar::{Etapa, Resultado, conciliar};
use reconciliacao::{camt053, ledger_csv, reais};
use std::fs::File;
// `Write` é a trait que dá ao BufWriter o `writeln!` usado em `gerar`; sem importá-la, o
// macro não compila.
use std::io::{BufReader, Write};
use std::process::ExitCode;
use std::time::Instant;

/// Lê os argumentos, roda a reconciliação e escolhe o código de saída do processo.
///
/// O código de saída é como um job agendado (cron, Airflow, um pipeline de CI) sabe o que
/// houve: 0 deu certo, 1 houve erro (arquivo ausente, XML inválido) e, com
/// `--falhar-se-divergir`, 2 quando há pendências. Assim o agendador pode alertar alguém sem
/// ler o texto do relatório.
fn main() -> ExitCode {
    // `skip(1)` pula o primeiro argumento, que é o caminho do próprio executável.
    let args: Vec<String> = std::env::args().skip(1).collect();
    if let Some(i) = args.iter().position(|a| a == "--gerar") {
        let n = args.get(i + 1).and_then(|s| s.parse().ok()).unwrap_or(100_000);
        gerar(n);
        return ExitCode::SUCCESS;
    }
    let falhar = args.iter().any(|a| a == "--falhar-se-divergir");
    let arquivos: Vec<&String> = args.iter().filter(|a| !a.starts_with("--")).collect();
    // `env!` lê uma variável de ambiente durante a COMPILAÇÃO (não ao rodar). O Cargo define
    // CARGO_MANIFEST_DIR como a pasta do Cargo.toml, então os arquivos padrão são achados de
    // qualquer diretório de onde se rode `cargo run`.
    let dir = env!("CARGO_MANIFEST_DIR");
    let extrato = arquivos.first().map(|s| s.to_string()).unwrap_or(format!("{dir}/dados/extrato-aurora-2027-01-04.xml"));
    let ledger = arquivos.get(1).map(|s| s.to_string()).unwrap_or(format!("{dir}/dados/ledger-aurora-2027-01-04.csv"));

    // `if` dentro de um braço do match é uma guarda: o braço só vale se a condição for true.
    // Os braços são testados em ordem, então Ok com pendências e sem a flag cai no segundo.
    match executar(&extrato, &ledger) {
        Ok(pendencias) if pendencias > 0 && falhar => ExitCode::from(2),
        Ok(_) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("erro: {e}");
            ExitCode::FAILURE
        }
    }
}

/// Lê os dois arquivos, concilia, imprime o relatório e devolve quantas pendências houve.
///
/// `Box<dyn std::error::Error>` é "qualquer tipo de erro": um ponteiro para um valor cujo tipo
/// só é conhecido ao rodar, desde que implemente a trait Error. Com ele, o `?` aceita tanto o
/// erro de abrir arquivo quanto o de ler o XML, e converte cada um sozinho para este tipo.
fn executar(caminho_extrato: &str, caminho_ledger: &str) -> Result<usize, Box<dyn std::error::Error>> {
    let inicio = Instant::now();
    let mut banco = Vec::new();
    // BufReader dá ao arquivo um buffer (8 KiB por padrão) e, com ele, a trait BufRead que
    // os leitores pedem. A closure `|l| banco.push(l)` é o "o que fazer com cada linha": aqui,
    // guardar, porque a conciliação precisa de todas. Ela altera `banco`, por isso é FnMut.
    let lidas = camt053::ler(BufReader::new(File::open(caminho_extrato)?), |l| banco.push(l))?;
    let ledger = ledger_csv::ler(BufReader::new(File::open(caminho_ledger)?))?;
    // Guardado antes porque `conciliar` toma posse de `ledger` (move): depois desta linha a
    // variável não pode mais ser usada, e o compilador recusaria um `ledger.len()` abaixo.
    let total_ledger = ledger.len();
    let resultados = conciliar(banco, ledger);

    println!("Reconciliação: {lidas} linhas do extrato x {total_ledger} do ledger ({} ms)\n", inicio.elapsed().as_millis());
    let mut pendencias = 0;
    // `&resultados` percorre emprestado, sem consumir o vetor (ainda usamos `len()` no fim).
    for r in &resultados {
        // Um braço para cada forma de Resultado; se alguém criar uma quinta forma no enum,
        // este match deixa de compilar até ganhar o braço novo.
        match r {
            Resultado::Conciliado { etapa, banco, ledger } => {
                let refs: Vec<&str> = ledger.iter().map(|l| l.referencia.as_str()).collect();
                let rotulo = match etapa {
                    Etapa::Exata => "ok exato      ",
                    Etapa::Tolerante => "ok tolerante  ",
                    Etapa::MuitosParaUm => "ok em lote    ",
                };
                // `{:>13}` alinha à direita em 13 colunas e `{:<15}` à esquerda em 15: é o que
                // deixa o relatório em colunas.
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
            Resultado::NaoContabilizadoNoBanco(b) => {
                pendencias += 1;
                // O EndToEndId e o status aparecem para quem investiga achar o lançamento nosso
                // que espera por este (em geral, um "só no ledger" com a mesma referência).
                let e2e = b.end_to_end_id.as_deref().unwrap_or("sem referência");
                println!("  NÃO CONTABIL. {:>13}  {} {} Sts {} \"{}\" (fora da conciliação)", reais(b.valor_centavos), b.ntry_ref, e2e, b.status, b.informacao);
            }
        }
    }
    let conciliados = resultados.len() - pendencias;
    println!("\n{conciliados} conciliados, {pendencias} pendências para investigar.");
    Ok(pendencias)
}

/// Escreve um extrato sintético grande, para ver o leitor em streaming com memória constante.
///
/// Cada lançamento vai numa linha só, com valores e EndToEndId variados. Com 500 mil linhas o
/// arquivo passa de 100 MB, o tamanho de um dia movimentado de uma conta grande.
fn gerar(n: usize) {
    let saida = std::io::stdout();
    // `lock()` trava a saída padrão uma vez (em vez de a cada escrita) e o BufWriter junta as
    // escritas em blocos: sem os dois, escrever 500 mil linhas seria bem mais lento.
    let mut w = std::io::BufWriter::new(saida.lock());
    // `let _ =` descarta o Result de propósito: se a saída fechar no meio (um `| head`), não
    // há o que fazer além de parar de escrever, e não queremos um aviso de Result ignorado.
    let _ = writeln!(w, "<Document><BkToCstmrStmt><Stmt>");
    for i in 0..n {
        let _ = writeln!(w, "<Ntry><NtryRef>n{i}</NtryRef><Amt Ccy=\"BRL\">{}.{:02}</Amt><CdtDbtInd>DBIT</CdtDbtInd>\
            <Sts><Cd>BOOK</Cd></Sts><BookgDt><Dt>2027-01-04</Dt></BookgDt><NtryDtls><TxDtls><Refs><EndToEndId>E2E{i}</EndToEndId></Refs></TxDtls></NtryDtls></Ntry>",
            (i % 900) + 1, i % 100);
    }
    let _ = writeln!(w, "</Stmt></BkToCstmrStmt></Document>");
}

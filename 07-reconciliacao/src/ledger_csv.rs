//! Leitura da exportação do ledger (exemplo 05): `data;referencia;descricao;valor_centavos`.
//!
//! O ledger é o nosso registro do que aconteceu; o extrato é o registro do banco. Este módulo
//! lê o nosso lado, um CSV separado por ponto e vírgula com cabeçalho na primeira linha (o
//! exemplo está em `dados/ledger-aurora-2027-01-04.csv`), e entrega as linhas para o módulo
//! `conciliar`. O valor já vem em centavos e com o mesmo sinal do extrato: negativo é dinheiro
//! saindo da conta no banco, positivo é dinheiro entrando.
//!
//! É um leitor simples de propósito: não trata aspas nem ponto e vírgula dentro da descrição.
//! Em produção, o crate `csv` cuida disso.

use std::io::{self, BufRead};

/// Um lançamento do ledger, como veio da exportação.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDoLedger {
    /// Data do lançamento no ledger, "AAAA-MM-DD". Pode diferir em um dia da data do banco.
    pub data: String,
    /// A referência que mandamos ao banco no pagamento (o EndToEndId, como "E2EPG1"), ou uma
    /// referência interna quando o banco não devolve a nossa (como "DEP-9", um depósito).
    pub referencia: String,
    /// Texto para quem investiga, como "pagamento mercado".
    pub descricao: String,
    /// Centavos com sinal, na mesma convenção de `LinhaDoExtrato::valor_centavos`.
    pub valor_centavos: i64,
}

/// Lê todas as linhas do CSV para um `Vec`. Ao contrário do extrato, o ledger de um dia de uma
/// conta cabe com folga na memória, e a conciliação precisa dele inteiro para montar o índice.
///
/// Uma linha com número de colunas errado ou valor que não é inteiro interrompe a leitura com
/// `Err`, informando o número da linha (contando o cabeçalho como linha 1).
pub fn ler<R: BufRead>(entrada: R) -> io::Result<Vec<LinhaDoLedger>> {
    let mut out = Vec::new();
    // `lines()` é um iterador de io::Result<String>, uma linha por vez; `enumerate()` junta o
    // número da linha a cada item, como (0, primeira), (1, segunda)...
    for (n, linha) in entrada.lines().enumerate() {
        // Um erro de leitura (arquivo corrompido, bytes que não são UTF-8) sobe com o `?`.
        let linha = linha?;
        if n == 0 || linha.trim().is_empty() {
            continue; // cabeçalho
        }
        // `&str` são fatias que apontam para dentro de `linha`, sem copiar o texto. Por isso
        // as colunas só viram String (com `.into()`) na hora de guardar na LinhaDoLedger.
        let c: Vec<&str> = linha.split(';').collect();
        if c.len() != 4 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, format!("linha {}: esperava 4 colunas", n + 1)));
        }
        // O tipo do `parse` (i64) é deduzido pelo campo `valor_centavos` onde `valor` é usado.
        let valor = c[3].trim().parse().map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("linha {}: {e}", n + 1)))?;
        out.push(LinhaDoLedger { data: c[0].into(), referencia: c[1].into(), descricao: c[2].into(), valor_centavos: valor });
    }
    Ok(out)
}

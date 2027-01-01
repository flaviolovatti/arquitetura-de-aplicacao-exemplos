//! Leitura da exportação do ledger (exemplo 05): `data;referencia;descricao;valor_centavos`.

use std::io::{self, BufRead};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDoLedger {
    pub data: String,
    pub referencia: String,
    pub descricao: String,
    pub valor_centavos: i64,
}

pub fn ler<R: BufRead>(entrada: R) -> io::Result<Vec<LinhaDoLedger>> {
    let mut out = Vec::new();
    for (n, linha) in entrada.lines().enumerate() {
        let linha = linha?;
        if n == 0 || linha.trim().is_empty() {
            continue; // cabeçalho
        }
        let c: Vec<&str> = linha.split(';').collect();
        if c.len() != 4 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, format!("linha {}: esperava 4 colunas", n + 1)));
        }
        let valor = c[3].trim().parse().map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("linha {}: {e}", n + 1)))?;
        out.push(LinhaDoLedger { data: c[0].into(), referencia: c[1].into(), descricao: c[2].into(), valor_centavos: valor });
    }
    Ok(out)
}

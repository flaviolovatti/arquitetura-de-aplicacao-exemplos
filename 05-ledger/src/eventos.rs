//! Os eventos do ledger: os fatos que aconteceram, no passado e imutáveis. É isto, e só isto,
//! que vai para o armazenamento. Saldo, extrato e relatórios são calculados a partir daqui.

use crate::dinheiro::Centavos;
use crate::lancamento::{Lado, Partida};

/// Natureza da conta contábil: diz de que lado o saldo "normal" fica.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Natureza {
    /// Ativo (ex.: dinheiro no banco): aumenta com débito.
    Ativo,
    /// Passivo (ex.: saldo que devemos ao cliente): aumenta com crédito.
    Passivo,
    /// Receita (ex.: tarifas): aumenta com crédito.
    Receita,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Evento {
    ContaAberta { conta: String, natureza: Natureza, pode_ficar_negativa: bool },
    LancamentoRegistrado { chave: String, data: String, descricao: String, referencia: String, partidas: Vec<Partida> },
}

// ------------------------------------------------------------------ formato em texto
//
// Uma linha por evento, campos separados por TAB. Simples de ler com `cat` e de processar
// com `grep`/`awk`, e é justamente por isso que logs de eventos costumam ser texto.
// Em produção: JSON com serde, ou Avro/Protobuf com um registro de esquemas.

impl Evento {
    pub fn para_linha(&self) -> String {
        match self {
            Evento::ContaAberta { conta, natureza, pode_ficar_negativa } => {
                format!("ContaAberta\t{}\t{:?}\t{}", esc(conta), natureza, pode_ficar_negativa)
            }
            Evento::LancamentoRegistrado { chave, data, descricao, referencia, partidas } => {
                let ps: Vec<String> = partidas
                    .iter()
                    .map(|p| format!("{}:{}:{}", esc(&p.conta), if p.lado == Lado::Debito { "D" } else { "C" }, p.valor.valor()))
                    .collect();
                format!("LancamentoRegistrado\t{}\t{}\t{}\t{}\t{}", esc(chave), data, esc(descricao), esc(referencia), ps.join(";"))
            }
        }
    }

    pub fn de_linha(linha: &str) -> Result<Evento, String> {
        let c: Vec<&str> = linha.split('\t').collect();
        match c.as_slice() {
            ["ContaAberta", conta, natureza, negativa] => Ok(Evento::ContaAberta {
                conta: desesc(conta),
                natureza: match *natureza {
                    "Ativo" => Natureza::Ativo,
                    "Passivo" => Natureza::Passivo,
                    "Receita" => Natureza::Receita,
                    outra => return Err(format!("natureza desconhecida: {outra}")),
                },
                pode_ficar_negativa: *negativa == "true",
            }),
            ["LancamentoRegistrado", chave, data, descricao, referencia, partidas] => {
                let mut ps = Vec::new();
                for p in partidas.split(';') {
                    // A conta pode conter ':' (ex.: "clientes:ana"), então o lado e o valor são lidos pela direita.
                    let mut partes = p.rsplitn(3, ':');
                    let valor: i64 = partes.next().ok_or("partida sem valor")?.parse().map_err(|e| format!("{e}"))?;
                    let lado = match partes.next() {
                        Some("D") => Lado::Debito,
                        Some("C") => Lado::Credito,
                        _ => return Err(format!("lado inválido em {p}")),
                    };
                    let conta = desesc(partes.next().ok_or("partida sem conta")?);
                    ps.push(Partida { conta, lado, valor: Centavos::new(valor) });
                }
                Ok(Evento::LancamentoRegistrado {
                    chave: desesc(chave),
                    data: data.to_string(),
                    descricao: desesc(descricao),
                    referencia: desesc(referencia),
                    partidas: ps,
                })
            }
            _ => Err(format!("linha inválida: {linha}")),
        }
    }
}

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\").replace('\t', "\\t").replace('\n', "\\n").replace(';', "\\s")
}

fn desesc(s: &str) -> String {
    let mut out = String::new();
    let mut it = s.chars();
    while let Some(c) = it.next() {
        if c == '\\' {
            match it.next() {
                Some('t') => out.push('\t'),
                Some('n') => out.push('\n'),
                Some('s') => out.push(';'),
                Some(o) => out.push(o),
                None => {}
            }
        } else {
            out.push(c);
        }
    }
    out
}

#[cfg(test)]
mod testes {
    use super::*;

    #[test]
    fn ida_e_volta_em_texto() {
        let e = Evento::LancamentoRegistrado {
            chave: "k;1".into(),
            data: "2027-01-04".into(),
            descricao: "pagamento\tloja".into(),
            referencia: "E2E1".into(),
            partidas: vec![Partida::debito("clientes:ana", Centavos::new(500)), Partida::credito("bancos:aurora", Centavos::new(500))],
        };
        assert_eq!(Evento::de_linha(&e.para_linha()), Ok(e));
    }
}

//! Os eventos do ledger: os fatos que aconteceram, no passado e imutáveis. É isto, e só isto,
//! que vai para o armazenamento. Saldo, extrato e relatórios são calculados a partir daqui.
//!
//! Papel no exemplo: `ledger.rs` decide e produz eventos; `armazem.rs` os grava (em memória
//! ou uma linha por evento num arquivo, com o formato de texto definido aqui) e os devolve
//! no replay; `Estado::aplicar` (em `ledger.rs`) os transforma de novo em saldos.
//!
//! Regra de event sourcing: um evento gravado nunca é alterado nem apagado. Um erro se
//! corrige com um lançamento novo (um estorno), e os dois ficam na história.

use crate::dinheiro::Centavos;
use crate::lancamento::{Lado, Partida};

/// Natureza da conta contábil: diz de que lado o saldo "normal" fica.
///
/// Com ela, o mesmo débito de R$ 120,00 aumenta o saldo de `bancos:aurora` (ativo) e diminui
/// o de `clientes:ana` (passivo). O ledger guarda tudo como "débitos menos créditos" e só
/// troca o sinal na hora de mostrar o saldo de passivos e receitas.
// `Copy` no derive: um valor deste enum é copiado, não movido, ao ser passado adiante
// (é tão pequeno quanto um número).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Natureza {
    /// Ativo (ex.: dinheiro no banco): aumenta com débito.
    Ativo,
    /// Passivo (ex.: saldo que devemos ao cliente): aumenta com crédito.
    Passivo,
    /// Receita (ex.: tarifas): aumenta com crédito.
    Receita,
}

// Um enum com dados: cada variante é um "formato" de evento, com os seus próprios campos.
// Quem recebe um `Evento` usa `match` para saber qual é e acessar os campos; o compilador
// não deixa esquecer uma variante.
/// Um fato do ledger. Só existem dois tipos de fato, e todo o estado sai deles.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Evento {
    /// Uma conta passou a existir. `pode_ficar_negativa` é falso para contas de cliente:
    /// a Ana não pode gastar mais do que tem.
    ContaAberta { conta: String, natureza: Natureza, pode_ficar_negativa: bool },
    /// Um lançamento balanceado foi aceito. `chave` é a chave de idempotência (a mesma
    /// chave nunca entra duas vezes), `data` é o dia contábil ("2027-01-04") e `referencia`
    /// é o EndToEndId que liga este lançamento ao pagamento e ao extrato do banco.
    LancamentoRegistrado { chave: String, data: String, descricao: String, referencia: String, partidas: Vec<Partida> },
}

// ------------------------------------------------------------------ formato em texto
//
// Uma linha por evento, campos separados por TAB. Simples de ler com `cat` e de processar
// com `grep`/`awk`, e é justamente por isso que logs de eventos costumam ser texto.
// Em produção: JSON com serde, ou Avro/Protobuf com um registro de esquemas.
//
// Exemplo de linha (TAB mostrado como →):
//   LancamentoRegistrado→pg-1→2027-01-04→pagamento→E2EPG1→clientes:ana:D:12000;bancos:aurora:C:12000

impl Evento {
    /// Serializa o evento numa linha de texto (sem o `\n` final; quem grava acrescenta).
    pub fn para_linha(&self) -> String {
        // `match self` sobre uma referência: os campos saem como referências também
        // (`conta` é `&String`), sem copiar nada.
        match self {
            Evento::ContaAberta { conta, natureza, pode_ficar_negativa } => {
                // `{:?}` usa o Debug gerado pelo derive: imprime "Ativo", "Passivo" ou
                // "Receita", exatamente os nomes que `de_linha` reconhece na volta.
                format!("ContaAberta\t{}\t{:?}\t{}", esc(conta), natureza, pode_ficar_negativa)
            }
            Evento::LancamentoRegistrado { chave, data, descricao, referencia, partidas } => {
                // Iteradores: `.iter()` percorre emprestando, `.map(|p| ...)` aplica uma
                // closure (função anônima) a cada partida e `.collect()` junta num Vec.
                let ps: Vec<String> = partidas
                    .iter()
                    .map(|p| format!("{}:{}:{}", esc(&p.conta), if p.lado == Lado::Debito { "D" } else { "C" }, p.valor.valor()))
                    .collect();
                format!("LancamentoRegistrado\t{}\t{}\t{}\t{}\t{}", esc(chave), data, esc(descricao), esc(referencia), ps.join(";"))
            }
        }
    }

    /// O caminho de volta: lê uma linha e reconstrói o evento, ou explica por que não deu.
    /// O armazém em arquivo usa o `Err` para pular uma linha truncada por uma queda.
    pub fn de_linha(linha: &str) -> Result<Evento, String> {
        let c: Vec<&str> = linha.split('\t').collect();
        // Padrão de fatia: `["ContaAberta", conta, natureza, negativa]` só casa se houver
        // exatamente 4 campos e o primeiro for esse texto; os outros viram variáveis. Uma
        // linha cortada no meio tem menos campos e cai no `_` do fim.
        match c.as_slice() {
            ["ContaAberta", conta, natureza, negativa] => Ok(Evento::ContaAberta {
                conta: desesc(conta),
                // `*natureza`: a variável é uma referência para o texto; o `*` olha o texto
                // em si para comparar com os literais.
                natureza: match *natureza {
                    "Ativo" => Natureza::Ativo,
                    "Passivo" => Natureza::Passivo,
                    "Receita" => Natureza::Receita,
                    // `return` dentro do match sai da função inteira com o erro.
                    outra => return Err(format!("natureza desconhecida: {outra}")),
                },
                pode_ficar_negativa: *negativa == "true",
            }),
            ["LancamentoRegistrado", chave, data, descricao, referencia, partidas] => {
                let mut ps = Vec::new();
                for p in partidas.split(';') {
                    // A conta pode conter ':' (ex.: "clientes:ana"), então o lado e o valor são lidos pela direita.
                    let mut partes = p.rsplitn(3, ':');
                    // `?` nos dois passos: se faltar o valor ou ele não for número, a função
                    // devolve o Err na hora. O `?` também converte o `&str` do erro em
                    // `String`, o tipo de erro que esta função declara.
                    let valor: i64 = partes.next().ok_or("partida sem valor")?.parse().map_err(|e| format!("{e}"))?;
                    let lado = match partes.next() {
                        Some("D") => Lado::Debito,
                        Some("C") => Lado::Credito,
                        _ => return Err(format!("lado inválido em {p}")),
                    };
                    let conta = desesc(partes.next().ok_or("partida sem conta")?);
                    // Não passa por `LancamentoBalanceado::novo`: o evento é um fato já
                    // validado quando foi gravado; a leitura só o reconstrói.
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

/// Escapa os caracteres que têm significado no formato: TAB separa campos, `\n` separa
/// eventos e `;` separa partidas. Sem isto, uma descrição com TAB quebraria a linha em
/// campos demais, e o evento seria lido errado ou descartado no replay.
/// A barra invertida é escapada primeiro, senão as barras inseridas depois seriam
/// escapadas de novo.
fn esc(s: &str) -> String {
    s.replace('\\', "\\\\").replace('\t', "\\t").replace('\n', "\\n").replace(';', "\\s")
}

/// Desfaz o `esc`, caractere por caractere.
fn desesc(s: &str) -> String {
    let mut out = String::new();
    let mut it = s.chars();
    // `while let Some(c) = it.next()`: repete enquanto o iterador devolver um caractere;
    // para no `None` (fim do texto).
    while let Some(c) = it.next() {
        if c == '\\' {
            match it.next() {
                Some('t') => out.push('\t'),
                Some('n') => out.push('\n'),
                Some('s') => out.push(';'),
                // Qualquer outro caractere depois da barra (inclusive a própria barra) vale
                // por si mesmo.
                Some(o) => out.push(o),
                // Barra solta no fim do texto: ignorada.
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

    /// Garante que gravar e ler de volta não perde nada, mesmo com os caracteres especiais
    /// do formato (`;` na chave, TAB na descrição, `:` no nome da conta). Prova serializando
    /// um evento com todos eles e comparando o resultado da leitura com o original.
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

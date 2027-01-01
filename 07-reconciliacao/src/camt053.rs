//! Leitor de camt.053 em streaming.
//!
//! Um extrato de um dia movimentado tem centenas de milhares de lançamentos. Carregar o XML
//! inteiro numa árvore (DOM) gasta memória proporcional ao arquivo; ler em streaming gasta
//! memória proporcional a UM lançamento. O leitor abaixo percorre o texto uma vez, mantém só
//! a pilha de elementos abertos e monta cada `<Ntry>` quando ele fecha.
//!
//! É um tokenizador mínimo (sem DTD, CDATA nem namespaces com prefixo), suficiente para o
//! formato dos exemplos. Em produção use `quick-xml`, que faz o mesmo com todos os casos.

use std::io::{self, BufRead};

/// Uma linha do extrato, já traduzida: valor com sinal (débito negativo) e em centavos.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDoExtrato {
    pub ntry_ref: String,
    pub valor_centavos: i64,
    pub data: String,
    pub end_to_end_id: Option<String>,
    pub informacao: String,
}

#[derive(Default)]
struct EmMontagem {
    ntry_ref: String,
    valor: String,
    moeda: String,
    sinal: String,
    data: String,
    e2e: Option<String>,
    info: String,
}

// <regiao streaming>
/// Lê todas as linhas do extrato chamando `ao_ler` para cada uma, sem guardar o documento.
pub fn ler<R: BufRead>(entrada: R, mut ao_ler: impl FnMut(LinhaDoExtrato)) -> io::Result<usize> {
    let mut pilha: Vec<String> = Vec::new();
    let mut atual: Option<EmMontagem> = None;
    let mut texto = String::new();
    let mut lidas = 0;

    for token in Tokens::new(entrada) {
        match token? {
            Token::Abre { nome, atributos } => {
                if nome == "Ntry" {
                    atual = Some(EmMontagem::default());
                }
                if nome == "Amt" {
                    if let Some(m) = atual.as_mut() {
                        m.moeda = atributos.into_iter().find(|(k, _)| k == "Ccy").map(|(_, v)| v).unwrap_or_default();
                    }
                }
                pilha.push(nome);
                texto.clear();
            }
            Token::Texto(t) => texto.push_str(&t),
            Token::Fecha(nome) => {
                let pai = pilha.iter().rev().nth(1).map(String::as_str);
                if let Some(m) = atual.as_mut() {
                    let t = texto.trim().to_string();
                    match (nome.as_str(), pai) {
                        ("NtryRef", Some("Ntry")) => m.ntry_ref = t,
                        ("Amt", Some("Ntry")) => m.valor = t,
                        ("CdtDbtInd", Some("Ntry")) => m.sinal = t,
                        ("Dt", Some("BookgDt")) => m.data = t,
                        ("EndToEndId", _) => m.e2e = Some(t).filter(|s| !s.is_empty()),
                        ("AddtlNtryInf", _) => m.info = t,
                        _ => {}
                    }
                }
                if nome == "Ntry" {
                    if let Some(m) = atual.take() {
                        ao_ler(fechar(m)?);
                        lidas += 1;
                    }
                }
                pilha.pop();
                texto.clear();
            }
        }
    }
    Ok(lidas)
}
// </regiao streaming>

fn fechar(m: EmMontagem) -> io::Result<LinhaDoExtrato> {
    let invalido = |msg: String| io::Error::new(io::ErrorKind::InvalidData, msg);
    if m.moeda != "BRL" {
        return Err(invalido(format!("{}: moeda {} não suportada", m.ntry_ref, m.moeda)));
    }
    let (inteiro, frac) = m.valor.split_once('.').unwrap_or((&m.valor, "0"));
    let frac = format!("{frac:0<2}");
    let centavos: i64 = inteiro.parse::<i64>().map_err(|e| invalido(format!("{}: {e}", m.ntry_ref)))? * 100
        + frac[..2].parse::<i64>().map_err(|e| invalido(format!("{}: {e}", m.ntry_ref)))?;
    let valor_centavos = match m.sinal.as_str() {
        "DBIT" => -centavos,
        "CRDT" => centavos,
        outro => return Err(invalido(format!("{}: CdtDbtInd inválido: {outro}", m.ntry_ref))),
    };
    Ok(LinhaDoExtrato { ntry_ref: m.ntry_ref, valor_centavos, data: m.data, end_to_end_id: m.e2e, informacao: m.info })
}

// ------------------------------------------------------------------ tokenizador

#[derive(Debug, PartialEq)]
enum Token {
    Abre { nome: String, atributos: Vec<(String, String)> },
    Fecha(String),
    Texto(String),
}

/// Iterador de tokens sobre qualquer `BufRead`, lendo uma linha por vez.
struct Tokens<R: BufRead> {
    entrada: R,
    buffer: String,
    pos: usize,
    pendentes: std::collections::VecDeque<Token>,
    fim: bool,
}

impl<R: BufRead> Tokens<R> {
    fn new(entrada: R) -> Self {
        Tokens { entrada, buffer: String::new(), pos: 0, pendentes: Default::default(), fim: false }
    }

    /// Garante que o buffer tenha um '>' à frente (tags podem quebrar linha).
    fn encher_ate(&mut self, c: char) -> io::Result<bool> {
        while !self.buffer[self.pos..].contains(c) {
            if self.pos > 0 {
                self.buffer.drain(..self.pos);
                self.pos = 0;
            }
            if self.entrada.read_line(&mut self.buffer)? == 0 {
                return Ok(false);
            }
        }
        Ok(true)
    }
}

impl<R: BufRead> Iterator for Tokens<R> {
    type Item = io::Result<Token>;

    fn next(&mut self) -> Option<Self::Item> {
        loop {
            if let Some(t) = self.pendentes.pop_front() {
                return Some(Ok(t));
            }
            if self.fim {
                return None;
            }
            match self.encher_ate('<') {
                Err(e) => return Some(Err(e)),
                Ok(false) => {
                    self.fim = true;
                    continue;
                }
                Ok(true) => {}
            }
            let inicio = self.pos + self.buffer[self.pos..].find('<').unwrap_or(0);
            let texto = &self.buffer[self.pos..inicio];
            if !texto.trim().is_empty() {
                self.pendentes.push_back(Token::Texto(desescapar(texto)));
            }
            self.pos = inicio;
            match self.encher_ate('>') {
                Err(e) => return Some(Err(e)),
                Ok(false) => {
                    self.fim = true;
                    continue;
                }
                Ok(true) => {}
            }
            let fim = self.pos + self.buffer[self.pos..].find('>').unwrap_or(0);
            let tag = self.buffer[self.pos + 1..fim].trim().to_string();
            self.pos = fim + 1;
            if tag.starts_with('?') || tag.starts_with('!') {
                continue; // declaração <?xml?> e comentários <!-- -->
            }
            if let Some(nome) = tag.strip_prefix('/') {
                self.pendentes.push_back(Token::Fecha(nome.trim().to_string()));
            } else {
                let autofechada = tag.ends_with('/');
                let corpo = tag.trim_end_matches('/');
                let (nome, resto) = corpo.split_once(char::is_whitespace).unwrap_or((corpo, ""));
                self.pendentes.push_back(Token::Abre { nome: nome.to_string(), atributos: atributos(resto) });
                if autofechada {
                    self.pendentes.push_back(Token::Fecha(nome.to_string()));
                }
            }
        }
    }
}

fn atributos(s: &str) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let mut resto = s.trim();
    while let Some((k, depois)) = resto.split_once('=') {
        let depois = depois.trim_start();
        let aspas = depois.chars().next().unwrap_or('"');
        let sem = &depois[1..];
        let fim = sem.find(aspas).unwrap_or(sem.len());
        out.push((k.trim().to_string(), desescapar(&sem[..fim])));
        resto = sem.get(fim + 1..).unwrap_or("").trim();
    }
    out
}

fn desescapar(s: &str) -> String {
    s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

#[cfg(test)]
mod testes {
    use super::*;

    #[test]
    fn le_lancamento_com_tag_quebrada_em_linhas_e_entidade() {
        let xml = "<Document><Ntry><NtryRef>x1</NtryRef><Amt\n Ccy=\"BRL\">10.5</Amt><CdtDbtInd>DBIT</CdtDbtInd>\
                   <BookgDt><Dt>2027-01-04</Dt></BookgDt><AddtlNtryInf>A &amp; B</AddtlNtryInf></Ntry></Document>";
        let mut linhas = Vec::new();
        let n = ler(xml.as_bytes(), |l| linhas.push(l)).expect("xml válido");
        assert_eq!(n, 1);
        assert_eq!(linhas[0].valor_centavos, -1050);
        assert_eq!(linhas[0].informacao, "A & B");
        assert_eq!(linhas[0].end_to_end_id, None);
    }

    #[test]
    fn recusa_moeda_diferente() {
        let xml = "<Ntry><NtryRef>x</NtryRef><Amt Ccy=\"USD\">1.00</Amt><CdtDbtInd>DBIT</CdtDbtInd></Ntry>";
        assert!(ler(xml.as_bytes(), |_| {}).is_err());
    }
}

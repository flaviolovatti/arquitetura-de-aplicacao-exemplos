//! Leitor de camt.053 em streaming.
//!
//! Um extrato de um dia movimentado tem centenas de milhares de lançamentos. Carregar o XML
//! inteiro numa árvore (DOM) gasta memória proporcional ao arquivo; ler em streaming gasta
//! memória proporcional a UM lançamento. O leitor abaixo percorre o texto uma vez, mantém só
//! a pilha de elementos abertos e monta cada `<Ntry>` quando ele fecha.
//!
//! É um tokenizador mínimo (sem DTD, CDATA nem namespaces com prefixo), suficiente para o
//! formato dos exemplos. Em produção use `quick-xml`, que faz o mesmo com todos os casos.
//!
//! O camt.053 é a mensagem ISO 20022 de extrato de fim de dia: um `Document` com um ou mais
//! `Stmt` (extratos de conta) e, dentro de cada um, um `Ntry` por lançamento. Este módulo
//! devolve cada `Ntry` como uma `LinhaDoExtrato`, que o módulo `conciliar` compara com as
//! linhas do ledger. O arquivo de exemplo está em `dados/extrato-aurora-2027-01-04.xml`.
//!
//! Há duas camadas. Embaixo, `Tokens` transforma texto em pedaços (abre tag, texto, fecha
//! tag). Em cima, `ler` acompanha em que elemento está e preenche os campos do lançamento.

// `BufRead` é a trait (interface) de leitores com buffer: um arquivo embrulhado num BufReader,
// um `&[u8]` na memória, a entrada padrão. Ela dá `read_line` e `lines`, que leem uma linha por
// vez sem carregar o resto. `self` no `use` importa o próprio módulo `io` (para `io::Result`).
use std::io::{self, BufRead};

/// Uma linha do extrato, já traduzida: valor com sinal (débito negativo) e em centavos.
///
/// O `#[derive(...)]` pede ao compilador implementações automáticas: `Debug` (imprimir com
/// `{:?}`), `Clone` (copiar explicitamente com `.clone()`), `PartialEq` e `Eq` (comparar com `==`,
/// usado nos testes).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDoExtrato {
    /// Identificador do lançamento dado pelo banco (`NtryRef`), por exemplo "aur-00102".
    /// Serve para o relatório e para conversar com o banco, não para conciliar.
    pub ntry_ref: String,
    /// Valor em centavos com sinal: positivo entrou dinheiro (`CRDT`), negativo saiu (`DBIT`).
    /// O mesmo sinal que o ledger usa, para que os dois lados possam ser comparados com `==`.
    pub valor_centavos: i64,
    /// Data contábil no banco (`BookgDt/Dt`), no formato "AAAA-MM-DD".
    pub data: String,
    /// A referência que nós mandamos no pagamento e o banco devolveu (`EndToEndId`).
    /// É `Option` porque nem todo lançamento tem: tarifas e depósitos de terceiros não têm.
    pub end_to_end_id: Option<String>,
    /// Texto livre do banco (`AddtlNtryInf`), como "TARIFA DE MANUTENCAO". Ajuda quem investiga.
    pub informacao: String,
    /// Status do lançamento no banco (`Sts`), o código como veio: `BOOK` (contabilizado),
    /// `PDNG` (pendente), `INFO` (só informativo). Fica o texto, e não um bool, porque quem
    /// investiga um lançamento que não concilia quer saber qual era o status.
    pub status: String,
}

impl LinhaDoExtrato {
    /// O banco já efetivou o lançamento? Só `BOOK` é dinheiro que de fato entrou ou saiu.
    /// Um `PDNG` pode ainda ser desfeito pelo banco (falta de saldo, bloqueio), então não serve
    /// de prova de que um pagamento nosso aconteceu e fica fora da conciliação.
    pub fn contabilizado(&self) -> bool {
        self.status == "BOOK"
    }
}

/// Os campos de um `Ntry` ainda como texto cru, enquanto o leitor está dentro dele.
/// Só quando o `</Ntry>` chega é que `fechar` valida e converte tudo numa `LinhaDoExtrato`:
/// assim os elementos podem vir em qualquer ordem dentro do `Ntry`.
/// `Default` cria o valor vazio (strings vazias, `None`) com `EmMontagem::default()`.
#[derive(Default)]
struct EmMontagem {
    ntry_ref: String,
    valor: String,
    moeda: String,
    sinal: String,
    data: String,
    e2e: Option<String>,
    info: String,
    status: String,
}

// <regiao streaming>
/// Lê todas as linhas do extrato chamando `ao_ler` para cada uma, sem guardar o documento.
///
/// `R: BufRead` é um parâmetro genérico: a função aceita qualquer leitor com buffer (arquivo,
/// bytes na memória nos testes) e o compilador gera uma versão específica para cada tipo usado.
/// `impl FnMut(LinhaDoExtrato)` aceita qualquer closure (função anônima, escrita `|l| ...`) que
/// receba uma linha; `FnMut` porque a closure pode alterar o que capturou, como o `Vec` em que
/// main.rs empilha as linhas. Quem decide o que fazer com cada linha é quem chama: guardar,
/// contar ou escrever num arquivo. É isso que permite memória constante.
///
/// Devolve `io::Result<usize>`: `Ok(quantas linhas)` ou `Err` com o primeiro problema (erro de
/// leitura, moeda diferente de BRL, valor, sinal ou status inválidos). As linhas entregues antes do
/// erro já foram passadas para `ao_ler`.
pub fn ler<R: BufRead>(entrada: R, mut ao_ler: impl FnMut(LinhaDoExtrato)) -> io::Result<usize> {
    // Os nomes dos elementos abertos, do mais externo ao mais interno. É tudo o que o leitor
    // lembra do documento: a profundidade do XML, não o tamanho do arquivo.
    let mut pilha: Vec<String> = Vec::new();
    // None fora de um Ntry; Some(lançamento em montagem) dentro de um.
    let mut atual: Option<EmMontagem> = None;
    // Texto acumulado desde a última tag (pode chegar em mais de um pedaço).
    let mut texto = String::new();
    let mut lidas = 0;

    // `Tokens` é um iterador (implementa a trait Iterator): o `for` pede um token de cada vez e
    // o tokenizador só lê do arquivo o necessário para produzir o próximo.
    for token in Tokens::new(entrada) {
        // Cada item é um io::Result<Token>. O `?` tira o Token de dentro do Ok ou, se for Err,
        // encerra `ler` devolvendo esse erro a quem chamou. O `match` em seguida escolhe o
        // braço pelo tipo de token; o compilador recusa o código se faltar algum caso do enum.
        match token? {
            // O padrão `Token::Abre { nome, atributos }` desmonta o token e cria duas variáveis.
            Token::Abre { nome, atributos } => {
                if nome == "Ntry" {
                    atual = Some(EmMontagem::default());
                }
                // A moeda vem de um atributo (`<Amt Ccy="BRL">`), por isso é lida na abertura,
                // e não no fechamento como os outros campos. Na abertura, o topo da pilha (ainda
                // sem o `Amt`) é o pai: só o `Amt` filho direto do Ntry é o do lançamento. Os de
                // `TxDtls/AmtDtls/...` podem estar em outra moeda (o valor original de um câmbio)
                // e, sem essa checagem, fariam um lançamento em reais ser recusado.
                if nome == "Amt" && pilha.last().map(String::as_str) == Some("Ntry") {
                    // `if let Some(m) = ...`: só entra se estiver dentro de um Ntry. `as_mut()`
                    // empresta o conteúdo do Option para alterar sem tirá-lo de lá.
                    if let Some(m) = atual.as_mut() {
                        m.moeda = atributos.into_iter().find(|(k, _)| k == "Ccy").map(|(_, v)| v).unwrap_or_default();
                    }
                }
                // `nome` é movido para dentro da pilha: a String passa a pertencer ao Vec e
                // a variável não pode mais ser usada aqui (ownership). Por isso vem por último.
                pilha.push(nome);
                texto.clear();
            }
            Token::Texto(t) => texto.push_str(&t),
            Token::Fecha(nome) => {
                // O topo da pilha é o elemento que está fechando; o seguinte (`nth(1)` de trás
                // para frente) é o pai. O pai desfaz ambiguidades: `Amt` direto no Ntry é o
                // valor do lançamento, `Amt` mais fundo (detalhes da transação) não é.
                let pai = pilha.iter().rev().nth(1).map(String::as_str);
                // O avô, para o `Cd` de `Ntry/Sts/Cd`: há outros `Cd` no Ntry (como em
                // `BkTxCd/Domn/Cd`) que não são o status.
                let avo = pilha.iter().rev().nth(2).map(String::as_str);
                if let Some(m) = atual.as_mut() {
                    let t = texto.trim().to_string();
                    // match sobre uma tupla (nome, pai): cada braço é um padrão, e `_` casa com
                    // qualquer coisa, e `if` depois do padrão é uma guarda (o braço só vale se ela
                    // for true). O último braço `_ => {}` ignora os elementos que não interessam
                    // (ValDt, BkTxCd...). Sem ele o código não compilaria.
                    // O status tem dois formatos: texto direto (`<Sts>BOOK</Sts>`, camt.053
                    // até a versão 02) ou um código dentro (`<Sts><Cd>BOOK</Cd></Sts>`, das
                    // versões mais novas). No segundo, quando o `Sts` fecha o texto já foi
                    // consumido pelo `Cd`, e a guarda impede de apagar o status com vazio.
                    // EndToEndId e AddtlNtryInf aceitam qualquer pai; se um Ntry tiver vários
                    // TxDtls (um lote detalhado), o último EndToEndId lido é o que fica.
                    match (nome.as_str(), pai) {
                        ("NtryRef", Some("Ntry")) => m.ntry_ref = t,
                        ("Amt", Some("Ntry")) => m.valor = t,
                        ("CdtDbtInd", Some("Ntry")) => m.sinal = t,
                        ("Sts", Some("Ntry")) if !t.is_empty() => m.status = t,
                        ("Cd", Some("Sts")) if avo == Some("Ntry") => m.status = t,
                        ("Dt", Some("BookgDt")) => m.data = t,
                        ("EndToEndId", _) => m.e2e = Some(t).filter(|s| !s.is_empty()),
                        ("AddtlNtryInf", _) => m.info = t,
                        _ => {}
                    }
                }
                if nome == "Ntry" {
                    // `take()` tira o valor do Option e deixa None no lugar: o lançamento sai
                    // da montagem (passa a ser de `fechar`) e o leitor volta a "fora de Ntry".
                    if let Some(m) = atual.take() {
                        // Se `fechar` recusar (moeda, valor, sinal ou status), o `?` interrompe
                        // a leitura inteira: um extrato com uma linha que não entendemos não
                        // pode ser conciliado pela metade em silêncio.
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

/// Valida e converte um lançamento montado: moeda tem de ser BRL, o valor em texto ("25.50")
/// vira centavos (2550) sem passar por ponto flutuante, `CdtDbtInd` vira o sinal e o status
/// tem de existir.
///
/// Recusar outra moeda é de propósito: somar reais com dólares daria um número sem sentido, e
/// o ledger deste exemplo só tem reais. Pelo mesmo motivo, um valor com frações de centavo
/// ("10.005") é recusado: arredondar ou cortar calado inventaria uma diferença de centavo que
/// ninguém saberia de onde veio. Zeros a mais ("10.500") não perdem nada e são aceitos.
fn fechar(m: EmMontagem) -> io::Result<LinhaDoExtrato> {
    // Uma closure que monta o erro, para não repetir `io::Error::new(...)` em quatro lugares.
    let invalido = |msg: String| io::Error::new(io::ErrorKind::InvalidData, msg);
    if m.moeda != "BRL" {
        return Err(invalido(format!("{}: moeda {} não suportada", m.ntry_ref, m.moeda)));
    }
    // O status é obrigatório no camt.053. Sem ele não há como saber se o lançamento já foi
    // efetivado, e supor "contabilizado" seria conciliar às cegas.
    if m.status.is_empty() {
        return Err(invalido(format!("{}: Sts ausente", m.ntry_ref)));
    }
    // "1500.00" vira ("1500", "00"); "10" (sem ponto) vira ("10", "0").
    let (inteiro, frac) = m.valor.split_once('.').unwrap_or((&m.valor, "0"));
    // Só dígitos depois do ponto (sem isto, "10.-5" daria -5 centavos) e nada além do centavo,
    // a não ser zeros. `get(2..)` devolve None se a fração tiver menos de 3 caracteres.
    if frac.is_empty() || !frac.bytes().all(|c| c.is_ascii_digit()) || frac.get(2..).is_some_and(|resto| resto.bytes().any(|c| c != b'0')) {
        return Err(invalido(format!("{}: valor {} não é um número com até duas casas decimais", m.ntry_ref, m.valor)));
    }
    // `{frac:0<2}`: alinha à esquerda completando com zeros até 2 caracteres, então "5" vira
    // "50" (10.5 são 10 reais e 50 centavos, não 5 centavos).
    let frac = format!("{frac:0<2}");
    // `map_err` troca o erro do parse pelo nosso, com o NtryRef na mensagem; o `?` devolve.
    let centavos: i64 = inteiro.parse::<i64>().map_err(|e| invalido(format!("{}: {e}", m.ntry_ref)))? * 100
        + frac[..2].parse::<i64>().map_err(|e| invalido(format!("{}: {e}", m.ntry_ref)))?;
    let valor_centavos = match m.sinal.as_str() {
        "DBIT" => -centavos,
        "CRDT" => centavos,
        outro => return Err(invalido(format!("{}: CdtDbtInd inválido: {outro}", m.ntry_ref))),
    };
    Ok(LinhaDoExtrato { ntry_ref: m.ntry_ref, valor_centavos, data: m.data, end_to_end_id: m.e2e, informacao: m.info, status: m.status })
}

// ------------------------------------------------------------------ tokenizador

/// Os pedaços em que o tokenizador quebra o XML.
///
/// Um `enum` de Rust é um tipo que é exatamente UMA de várias formas, e cada forma pode
/// carregar dados diferentes: `Abre` leva nome e atributos, `Fecha` e `Texto` levam uma String.
/// O `match` sobre um Token precisa tratar as três formas, e o compilador confere isso.
#[derive(Debug, PartialEq)]
enum Token {
    Abre { nome: String, atributos: Vec<(String, String)> },
    Fecha(String),
    Texto(String),
}

/// Iterador de tokens sobre qualquer `BufRead`, lendo uma linha por vez.
///
/// A memória usada é a do trecho ainda não consumido do buffer (em geral, uma ou duas linhas
/// do arquivo), e não a do arquivo inteiro.
struct Tokens<R: BufRead> {
    entrada: R,
    /// Texto lido e ainda não totalmente consumido.
    buffer: String,
    /// Até onde o buffer já foi consumido; o que está antes de `pos` pode ser descartado.
    pos: usize,
    /// Tokens já produzidos e ainda não entregues. Uma passada pode gerar até três (texto,
    /// abre e, numa tag autofechada como `<X/>`, fecha), e `next` entrega um por vez.
    /// VecDeque é uma fila com inserção no fim e retirada no começo em tempo constante.
    pendentes: std::collections::VecDeque<Token>,
    /// A entrada acabou; depois de esvaziar `pendentes`, o iterador termina.
    fim: bool,
}

// `impl` junta os métodos de um tipo. `Self` é o próprio tipo (aqui, `Tokens<R>`).
impl<R: BufRead> Tokens<R> {
    /// Cria o tokenizador sem ler nada ainda: a leitura só acontece quando alguém pede o
    /// primeiro token.
    fn new(entrada: R) -> Self {
        Tokens { entrada, buffer: String::new(), pos: 0, pendentes: Default::default(), fim: false }
    }

    /// Garante que o buffer tenha o caractere `c` (`'<'` ou `'>'`) à frente de `pos`, lendo mais
    /// linhas se preciso (tags podem quebrar linha, como `<Amt` numa linha e `Ccy="BRL">` na
    /// outra). Devolve `Ok(false)` se o arquivo acabou antes.
    fn encher_ate(&mut self, c: char) -> io::Result<bool> {
        while !self.buffer[self.pos..].contains(c) {
            // Antes de ler mais, joga fora o que já foi consumido. Sem isto o buffer cresceria
            // até o tamanho do arquivo e o "streaming" seria só de nome.
            if self.pos > 0 {
                self.buffer.drain(..self.pos);
                self.pos = 0;
            }
            // read_line acrescenta a próxima linha ao buffer e devolve quantos bytes leu;
            // 0 significa fim do arquivo. O `?` repassa um erro de leitura (disco, permissão).
            if self.entrada.read_line(&mut self.buffer)? == 0 {
                return Ok(false);
            }
        }
        Ok(true)
    }
}

// Implementar a trait Iterator é escrever um método: `next`, que devolve Some(próximo item)
// ou None quando acabou. Com isso, `for token in Tokens::new(...)` funciona, e também todos os
// adaptadores de iterador (map, filter, take...). O item é um Result porque ler pode falhar.
impl<R: BufRead> Iterator for Tokens<R> {
    type Item = io::Result<Token>;

    /// Entrega o próximo token. Cada volta do `loop` consome uma tag (e o texto antes dela);
    /// o `continue` pula tags que não geram token, como a declaração `<?xml ...?>`.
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
            // Tudo entre `pos` e o próximo '<' é texto; espaços e quebras de linha entre tags
            // são descartados. Os índices são de bytes, e '<' e '>' ocupam um byte em UTF-8,
            // então fatiar a String nesses pontos nunca corta um caractere acentuado ao meio.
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
            // A tag é o que está entre '<' e '>' (um '>' dentro de um atributo entre aspas a
            // quebraria; XML real escreve `&gt;` ali, então não acontece no formato do banco).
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

/// Lê os atributos de uma tag (o texto depois do nome, como `Ccy="BRL"`) em pares
/// (nome, valor). Aceita aspas duplas ou simples.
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

/// Troca as cinco entidades predefinidas do XML pelos caracteres que elas representam
/// (`"A &amp; B"` vira `"A & B"`). Entidades numéricas, como `&#233;`, não são tratadas.
fn desescapar(s: &str) -> String {
    // `&amp;` por último: se viesse primeiro, "&amp;lt;" (que significa o texto "&lt;")
    // viraria "&lt;" e depois "<", desescapando duas vezes.
    s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

#[cfg(test)]
mod testes {
    use super::*;

    // Prova que o tokenizador aguenta o que o streaming linha a linha complica: a tag `<Amt`
    // quebrada em duas linhas (o \n antes de Ccy), a entidade `&amp;` no texto, o valor "10.5"
    // com uma casa só (tem que dar 1050 centavos) e o DBIT virando sinal negativo. Também
    // confere que um Ntry sem EndToEndId fica com None, e não com uma string vazia.
    // `xml.as_bytes()` serve de BufRead: um `&[u8]` na memória já implementa a trait.
    #[test]
    fn le_lancamento_com_tag_quebrada_em_linhas_e_entidade() {
        let xml = "<Document><Ntry><NtryRef>x1</NtryRef><Amt\n Ccy=\"BRL\">10.5</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts>BOOK</Sts>\
                   <BookgDt><Dt>2027-01-04</Dt></BookgDt><AddtlNtryInf>A &amp; B</AddtlNtryInf></Ntry></Document>";
        let mut linhas = Vec::new();
        let n = ler(xml.as_bytes(), |l| linhas.push(l)).expect("xml válido");
        assert_eq!(n, 1);
        assert_eq!(linhas[0].valor_centavos, -1050);
        assert_eq!(linhas[0].informacao, "A & B");
        assert_eq!(linhas[0].end_to_end_id, None);
    }

    // Prova que um lançamento em outra moeda (USD) faz a leitura falhar com Err, em vez de
    // virar centavos de real e ser conciliado com valor errado.
    #[test]
    fn recusa_moeda_diferente() {
        let xml = "<Ntry><NtryRef>x</NtryRef><Amt Ccy=\"USD\">1.00</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts>BOOK</Sts></Ntry>";
        assert!(ler(xml.as_bytes(), |_| {}).is_err());
    }

    // Prova que a moeda vem só do `Amt` filho direto do `Ntry`: um detalhe da transação em
    // dólar (o valor original de uma operação de câmbio) não faz o lançamento em reais ser
    // recusado como estrangeiro.
    #[test]
    fn moeda_dos_detalhes_nao_conta() {
        let xml = "<Ntry><NtryRef>x</NtryRef><Amt Ccy=\"BRL\">5.00</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts>BOOK</Sts>\
                   <NtryDtls><TxDtls><AmtDtls><InstdAmt><Amt Ccy=\"USD\">1.00</Amt></InstdAmt></AmtDtls></TxDtls></NtryDtls></Ntry>";
        let mut linhas = Vec::new();
        ler(xml.as_bytes(), |l| linhas.push(l)).expect("lançamento em BRL");
        assert_eq!(linhas[0].valor_centavos, -500);
    }

    // Prova que um valor com casas além do centavo ("10.005") é erro de leitura, em vez de
    // perder o meio centavo calado e virar R$ 10,00.
    #[test]
    fn recusa_mais_de_duas_casas_decimais() {
        let xml = "<Ntry><NtryRef>x</NtryRef><Amt Ccy=\"BRL\">10.005</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts>BOOK</Sts></Ntry>";
        assert!(ler(xml.as_bytes(), |_| {}).is_err());
    }

    // Prova que o status é lido nos dois formatos e só do `Ntry/Sts`: o `Cd` de `BkTxCd` (o
    // código da transação) não o sobrescreve, e um Ntry sem `Sts` é recusado.
    #[test]
    fn le_status_nos_dois_formatos_e_exige_sts() {
        let ntry = |sts: &str| {
            format!("<Ntry><NtryRef>x</NtryRef><Amt Ccy=\"BRL\">1.00</Amt><CdtDbtInd>DBIT</CdtDbtInd>{sts}<BkTxCd><Domn><Cd>PMNT</Cd></Domn></BkTxCd></Ntry>")
        };
        for (sts, esperado) in [("<Sts>PDNG</Sts>", "PDNG"), ("<Sts><Cd>BOOK</Cd></Sts>", "BOOK")] {
            let mut linhas = Vec::new();
            ler(ntry(sts).as_bytes(), |l| linhas.push(l)).expect("xml válido");
            assert_eq!(linhas[0].status, esperado);
        }
        assert!(ler(ntry("").as_bytes(), |_| {}).is_err());
    }
}

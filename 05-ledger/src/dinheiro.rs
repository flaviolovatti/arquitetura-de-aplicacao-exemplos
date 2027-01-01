//! Dinheiro como inteiro de centavos, num tipo próprio.
//!
//! `Centavos` é um "newtype": por baixo é um `i64`, mas o compilador não deixa somar centavos
//! com um número qualquer (uma quantidade, um id). E toda soma é verificada: estouro vira
//! erro em vez de dar a volta em silêncio, que é o que um `i64` comum faz em modo release.
//!
//! Papel no exemplo: é o tipo de todo valor do ledger. `lancamento.rs` usa `Centavos` nas
//! partidas, `ledger.rs` nos saldos e no extrato, e o `Display` daqui é o que aparece na
//! saída da demo ("R$ 1.028,60").
//!
//! Por que inteiro e não `f64`: ponto flutuante binário não representa 0,10 exatamente, e
//! somar milhares de centavos em `f64` acumula erro. Em inteiro de centavos, R$ 120,00 é
//! exatamente 12000.

// `use` traz nomes de outros módulos para este arquivo (como `import` em Java ou Go).
use std::fmt;
use std::ops::Neg;

// `#[derive(...)]` pede ao compilador que escreva sozinho a implementação destas traits:
// Debug (imprimir com {:?}), Clone/Copy (copiar o valor em vez de "mover"; barato, é só
// um i64), PartialEq/Eq (==), PartialOrd/Ord (<, >), Hash (chave de HashMap) e Default
// (valor padrão, aqui 0).
/// Uma quantia em centavos de real. R$ 120,00 é `Centavos::new(12_000)`.
///
/// O campo `i64` é privado (não tem `pub`): fora deste módulo, só se cria um `Centavos` por
/// [`Centavos::new`] e só se lê o número por [`Centavos::valor`]. Assim ninguém soma
/// centavos com um `i64` solto por engano: `Centavos + i64` nem compila.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
// "Tuple struct" com um campo só: é a forma do newtype em Rust. Custo zero em tempo de
// execução (na memória é só o i64), mas para o compilador é um tipo diferente.
pub struct Centavos(i64);

// `impl Tipo { ... }` é onde ficam os métodos do tipo.
impl Centavos {
    /// R$ 0,00. Constante para não espalhar `Centavos::new(0)` pelo código.
    pub const ZERO: Centavos = Centavos(0);

    // `const fn`: pode ser avaliada em tempo de compilação, por isso serve em constantes.
    /// Cria uma quantia a partir de um número de centavos (pode ser negativo: saldos e
    /// efeitos de saída de dinheiro são negativos).
    pub const fn new(valor: i64) -> Self {
        Centavos(valor)
    }

    // `self` (sem &) recebe o valor por cópia; funciona porque Centavos é Copy.
    // `self.0` lê o primeiro (e único) campo da tuple struct.
    /// O número de centavos por baixo. Usado na fronteira com o mundo de fora (o arquivo
    /// de eventos e o CSV da reconciliação gravam o inteiro puro).
    pub const fn valor(self) -> i64 {
        self.0
    }

    /// Soma verificada: `None` em caso de estouro.
    ///
    /// `Option<T>` é o jeito de Rust dizer "talvez não haja valor": ou `Some(valor)`, ou
    /// `None`. Não existe `null`; quem chama é obrigado a tratar o `None`.
    pub fn somar(self, outro: Centavos) -> Option<Centavos> {
        // `checked_add` devolve None se o resultado não cabe em i64. Um `+` comum, em build
        // release, daria a volta (i64::MAX + 1 vira um número negativo enorme) em silêncio:
        // o saldo de alguém viraria negativo sem nenhum erro.
        // `.map(Centavos)`: se for Some(n), embrulha n em Centavos; o nome de uma tuple
        // struct funciona como função construtora.
        self.0.checked_add(outro.0).map(Centavos)
    }

    /// Verdadeiro se a quantia é maior que zero. Partidas de lançamento exigem isso.
    pub fn eh_positivo(self) -> bool {
        self.0 > 0
    }
}

/// Permite escrever `-valor` com `Centavos`. É como o ledger transforma um crédito em efeito
/// negativo e muda o sinal de saldos de passivo.
///
/// Uma trait é um contrato de comportamento (parecido com uma interface). `Neg` é a trait
/// do operador `-` unário: implementá-la é o que faz `-x` compilar para este tipo.
impl Neg for Centavos {
    // "Tipo associado": a trait pergunta qual é o tipo do resultado de `-x`.
    type Output = Centavos;
    fn neg(self) -> Centavos {
        // Sem verificação: só -i64::MIN estouraria, e um valor desses já teria sido
        // recusado pelas somas verificadas muito antes.
        Centavos(-self.0)
    }
}

/// `Display` é a trait da formatação "para humanos": com ela, `format!("{}", c)` e
/// `c.to_string()` funcionam.
impl fmt::Display for Centavos {
    // `&self`: recebe uma referência (um empréstimo só de leitura), não o valor.
    // `&mut fmt::Formatter`: empréstimo com permissão de escrita, para escrever o texto.
    // `'_` é um "lifetime" anônimo: diz que o Formatter guarda uma referência que o
    // compilador acompanha sozinho. Dá para ler só como "uma referência qualquer".
    /// Formata como "R$ 1.234,56".
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let sinal = if self.0 < 0 { "-" } else { "" };
        // `unsigned_abs` em vez de `abs`: `i64::MIN.abs()` estouraria; o valor absoluto
        // sem sinal (u64) sempre cabe.
        let abs = self.0.unsigned_abs();
        let inteiro = (abs / 100).to_string();
        let mut com_pontos = String::new();
        // Põe um ponto antes de cada grupo de três dígitos contado da direita:
        // "1234567" vira "1.234.567".
        for (i, c) in inteiro.chars().enumerate() {
            if i > 0 && (inteiro.len() - i) % 3 == 0 {
                com_pontos.push('.');
            }
            com_pontos.push(c);
        }
        // `write!` escreve no formatador; `{:02}` completa os centavos com zero à esquerda
        // (5 centavos vira "05").
        write!(f, "{sinal}R$ {com_pontos},{:02}", abs % 100)
    }
}

// `#[cfg(test)]`: este módulo só é compilado em `cargo test`; não entra no programa normal.
#[cfg(test)]
mod testes {
    // `super::*` traz tudo do módulo de cima (este arquivo) para dentro do módulo de testes.
    use super::*;

    /// Garante o formato brasileiro da saída: ponto no milhar, vírgula nos centavos e sinal
    /// antes do "R$". Prova comparando o texto gerado com o esperado em dois extremos: um
    /// valor com vários milhares e um valor negativo menor que um real.
    #[test]
    fn formata_com_separador_de_milhar() {
        assert_eq!(Centavos::new(12_345_678).to_string(), "R$ 123.456,78");
        assert_eq!(Centavos::new(-5).to_string(), "-R$ 0,05");
    }

    /// Garante que estouro não passa em silêncio: somar 1 ao maior `i64` possível devolve
    /// `None` em vez de um número negativo.
    #[test]
    fn estouro_vira_none() {
        assert_eq!(Centavos::new(i64::MAX).somar(Centavos::new(1)), None);
    }
}

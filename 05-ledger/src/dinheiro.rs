//! Dinheiro como inteiro de centavos, num tipo próprio.
//!
//! `Centavos` é um "newtype": por baixo é um `i64`, mas o compilador não deixa somar centavos
//! com um número qualquer (uma quantidade, um id). E toda soma é verificada: estouro vira
//! erro em vez de dar a volta em silêncio, que é o que um `i64` comum faz em modo release.

use std::fmt;
use std::ops::Neg;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct Centavos(i64);

impl Centavos {
    pub const ZERO: Centavos = Centavos(0);

    pub const fn new(valor: i64) -> Self {
        Centavos(valor)
    }

    pub const fn valor(self) -> i64 {
        self.0
    }

    /// Soma verificada: `None` em caso de estouro.
    pub fn somar(self, outro: Centavos) -> Option<Centavos> {
        self.0.checked_add(outro.0).map(Centavos)
    }

    pub fn eh_positivo(self) -> bool {
        self.0 > 0
    }
}

impl Neg for Centavos {
    type Output = Centavos;
    fn neg(self) -> Centavos {
        Centavos(-self.0)
    }
}

impl fmt::Display for Centavos {
    /// Formata como "R$ 1.234,56".
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let sinal = if self.0 < 0 { "-" } else { "" };
        let abs = self.0.unsigned_abs();
        let inteiro = (abs / 100).to_string();
        let mut com_pontos = String::new();
        for (i, c) in inteiro.chars().enumerate() {
            if i > 0 && (inteiro.len() - i) % 3 == 0 {
                com_pontos.push('.');
            }
            com_pontos.push(c);
        }
        write!(f, "{sinal}R$ {com_pontos},{:02}", abs % 100)
    }
}

#[cfg(test)]
mod testes {
    use super::*;

    #[test]
    fn formata_com_separador_de_milhar() {
        assert_eq!(Centavos::new(12_345_678).to_string(), "R$ 123.456,78");
        assert_eq!(Centavos::new(-5).to_string(), "-R$ 0,05");
    }

    #[test]
    fn estouro_vira_none() {
        assert_eq!(Centavos::new(i64::MAX).somar(Centavos::new(1)), None);
    }
}

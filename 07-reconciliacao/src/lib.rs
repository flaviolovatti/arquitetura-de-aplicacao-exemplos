//! Reconciliação do extrato bancário (ISO 20022 camt.053) com o ledger.
//!
//! Reconciliar é responder, linha a linha: "o que o banco diz que aconteceu bate com o que
//! nós registramos?". Tudo que não bate vira uma lista de trabalho para alguém investigar,
//! e é essa lista, não o "tudo certo", o produto da reconciliação.

pub mod camt053;
pub mod conciliar;
pub mod ledger_csv;

/// Dias desde 1970-01-01 para uma data "AAAA-MM-DD" (algoritmo de Howard Hinnant).
/// Serve para comparar datas com tolerância sem depender de um crate de datas (em produção: `chrono` ou `jiff`).
pub fn dias(data: &str) -> Option<i64> {
    let mut p = data.split('-');
    let (y, m, d): (i64, i64, i64) = (p.next()?.parse().ok()?, p.next()?.parse().ok()?, p.next()?.parse().ok()?);
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    Some(era * 146_097 + doe - 719_468)
}

/// Centavos em texto "R$ 1.234,56".
pub fn reais(c: i64) -> String {
    let sinal = if c < 0 { "-" } else { "" };
    let abs = c.unsigned_abs();
    let inteiro = (abs / 100).to_string();
    let mut s = String::new();
    for (i, ch) in inteiro.chars().enumerate() {
        if i > 0 && (inteiro.len() - i) % 3 == 0 {
            s.push('.');
        }
        s.push(ch);
    }
    format!("{sinal}R$ {s},{:02}", abs % 100)
}

#[cfg(test)]
mod testes {
    #[test]
    fn dias_entre_datas() {
        assert_eq!(super::dias("1970-01-01"), Some(0));
        assert_eq!(super::dias("2027-01-04").zip(super::dias("2027-01-03")).map(|(a, b)| a - b), Some(1));
        assert_eq!(super::dias("2024-03-01").zip(super::dias("2024-02-28")).map(|(a, b)| a - b), Some(2)); // ano bissexto
    }
}

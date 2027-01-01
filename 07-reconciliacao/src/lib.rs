//! Reconciliação do extrato bancário (ISO 20022 camt.053) com o ledger.
//!
//! Reconciliar é responder, linha a linha: "o que o banco diz que aconteceu bate com o que
//! nós registramos?". Tudo que não bate vira uma lista de trabalho para alguém investigar,
//! e é essa lista, não o "tudo certo", o produto da reconciliação.
//!
//! Este arquivo é a raiz da biblioteca (o crate `reconciliacao`). Ele declara os três módulos
//! e guarda duas funções pequenas que mais de um módulo usa. O fluxo completo é: o módulo
//! `camt053` lê o extrato do banco (XML), o módulo `ledger_csv` lê a exportação do ledger
//! (exemplo 05) e o módulo `conciliar` cruza os dois. O binário em `main.rs` junta tudo e
//! imprime o relatório; `tests/dados_de_exemplo.rs` faz o mesmo e confere as contagens.
//!
//! Em Rust, `//!` documenta o item que contém o comentário (aqui, o crate inteiro) e `///`
//! documenta o item logo abaixo. Os dois viram a documentação gerada por `cargo doc`.

// `pub mod x;` diz ao compilador "existe um módulo x em src/x.rs, e ele é visível de fora do
// crate". Sem o `pub`, main.rs e os testes de integração (que são outros crates) não o veriam.
pub mod camt053;
pub mod conciliar;
pub mod ledger_csv;

/// Dias desde 1970-01-01 para uma data "AAAA-MM-DD" (algoritmo de Howard Hinnant).
/// Serve para comparar datas com tolerância sem depender de um crate de datas (em produção: `chrono` ou `jiff`).
///
/// Devolve `Option<i64>`: `Some(n)` quando a data tem três partes numéricas e `None` quando
/// não tem. `Option` é o jeito de Rust dizer "pode não haver valor" sem usar nulo; quem chama
/// é obrigado a tratar os dois casos. Não confere se o dia existe (2027-02-31 passa).
///
/// A ideia do algoritmo: começar o ano em março, para que o dia extra de fevereiro dos anos
/// bissextos caia no fim do ano e não atrapalhe a conta dos meses, e contar em "eras" de 400
/// anos, porque o calendário gregoriano se repete exatamente a cada 400 anos (146.097 dias).
pub fn dias(data: &str) -> Option<i64> {
    let mut p = data.split('-');
    // `?` depois de um Option: se for None, a função devolve None na hora. Três `?` numa linha
    // substituem três ifs de "faltou a parte" ou "não é número". `.ok()` converte o Result do
    // parse num Option, descartando a mensagem de erro (aqui só importa se deu certo).
    let (y, m, d): (i64, i64, i64) = (p.next()?.parse().ok()?, p.next()?.parse().ok()?, p.next()?.parse().ok()?);
    // Janeiro e fevereiro contam como meses 11 e 12 do ano anterior (o ano começa em março).
    let y = if m <= 2 { y - 1 } else { y };
    // div_euclid arredonda para baixo também com negativos (anos antes do ano 0), ao contrário
    // do `/`, que arredonda para zero.
    let era = y.div_euclid(400);
    let yoe = y - era * 400; // ano dentro da era, de 0 a 399
    // Dia dentro do ano (contando de 1º de março). A fração 153/5 reproduz o padrão de meses
    // de 31 e 30 dias de março a fevereiro sem precisar de uma tabela.
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    // Dia dentro da era: 365 por ano, mais um a cada 4 anos, menos um a cada 100.
    // (A regra "mais um a cada 400" já está embutida no tamanho da era.)
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    // 146_097 = dias em 400 anos; 719_468 = dias de 0000-03-01 até 1970-01-01, para que
    // 1970-01-01 dê 0. O `_` em números é só separador visual, como o ponto em 146.097.
    Some(era * 146_097 + doe - 719_468)
}

/// Centavos em texto "R$ 1.234,56".
///
/// Dinheiro anda pelo programa inteiro como `i64` de centavos e só vira texto aqui, na hora
/// de imprimir. Com `f64`, 0,1 + 0,2 não dá exatamente 0,3, e somar milhares de lançamentos
/// acumularia erro de arredondamento justamente num programa que procura diferenças de centavos.
pub fn reais(c: i64) -> String {
    let sinal = if c < 0 { "-" } else { "" };
    // unsigned_abs devolve u64 e funciona até para i64::MIN, cujo `abs()` estouraria.
    let abs = c.unsigned_abs();
    let inteiro = (abs / 100).to_string();
    let mut s = String::new();
    // Ponto de milhar: antes de cada dígito que tenha um múltiplo de 3 dígitos à sua direita.
    for (i, ch) in inteiro.chars().enumerate() {
        if i > 0 && (inteiro.len() - i) % 3 == 0 {
            s.push('.');
        }
        s.push(ch);
    }
    // `{:02}`: pelo menos dois dígitos, completando com zero à esquerda (5 centavos vira ",05").
    format!("{sinal}R$ {s},{:02}", abs % 100)
}

// `#[cfg(test)]`: este módulo só é compilado em `cargo test`; não entra no binário final.
#[cfg(test)]
mod testes {
    // Garante que a conversão de datas serve para medir distância em dias: a origem dá 0, dois
    // dias seguidos dão 1 e, num ano bissexto, de 28/02 a 01/03 dão 2 (porque existe o 29/02).
    // `zip` junta dois Option num só (Some só se os dois forem Some) para poder subtrair.
    #[test]
    fn dias_entre_datas() {
        assert_eq!(super::dias("1970-01-01"), Some(0));
        assert_eq!(super::dias("2027-01-04").zip(super::dias("2027-01-03")).map(|(a, b)| a - b), Some(1));
        assert_eq!(super::dias("2024-03-01").zip(super::dias("2024-02-28")).map(|(a, b)| a - b), Some(2)); // ano bissexto
    }
}

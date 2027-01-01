//! Lançamentos contábeis e a regra de ouro da dupla entrada: em todo lançamento, a soma dos
//! débitos é igual à soma dos créditos. Dinheiro não aparece nem some; só muda de conta.
//!
//! Papel no exemplo: é a porta de entrada. Quem quer registrar algo no ledger monta
//! `Partida`s e chama [`LancamentoBalanceado::novo`]; se o lançamento não fechar, a resposta
//! é um `ErroDeLancamento` e nada chega ao `Ledger` (`ledger.rs`), que só aceita o tipo
//! validado. As partidas validadas viram o evento `LancamentoRegistrado` (`eventos.rs`).
//!
//! Vocabulário: um lançamento é um fato contábil (um depósito, um pagamento); cada linha dele
//! é uma partida, que diz qual conta, de que lado (débito ou crédito) e quanto.

use crate::dinheiro::Centavos;
use std::fmt;

// `enum` em Rust é um tipo com um conjunto fechado de variantes; aqui, sem dados, é como um
// enum de Java. Mais abaixo, `ErroDeLancamento` mostra variantes que carregam dados.
/// Lado de uma partida. Débito e crédito não querem dizer "tirar" e "pôr": o efeito no saldo
/// depende da natureza da conta (ver `Natureza` em `eventos.rs`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Lado {
    /// Lado esquerdo do razão. Aumenta contas de ativo (o dinheiro no banco Aurora).
    Debito,
    /// Lado direito do razão. Aumenta contas de passivo (o que devemos à Ana) e de receita.
    Credito,
}

// `String` é um texto "dono" (alocado, a struct é responsável por ele); `&str`, usado nos
// parâmetros mais abaixo, é só um empréstimo de um texto de outra pessoa.
/// Uma linha do lançamento: uma conta, um lado, um valor (sempre positivo).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Partida {
    /// Nome da conta, no formato "grupo:nome" (ex.: "clientes:ana", "bancos:aurora").
    pub conta: String,
    /// Débito ou crédito.
    pub lado: Lado,
    /// Sempre maior que zero; o sinal vem do lado. `LancamentoBalanceado::novo` confere.
    pub valor: Centavos,
}

impl Partida {
    // `&str` em vez de `String`: quem chama passa um texto emprestado ("clientes:ana") e a
    // função faz a cópia própria com `to_string()`, porque a Partida precisa ser dona dele.
    /// Partida de débito na conta `conta`.
    pub fn debito(conta: &str, valor: Centavos) -> Self {
        Partida { conta: conta.to_string(), lado: Lado::Debito, valor }
    }

    /// Partida de crédito na conta `conta`.
    pub fn credito(conta: &str, valor: Centavos) -> Self {
        Partida { conta: conta.to_string(), lado: Lado::Credito, valor }
    }

    /// Efeito no saldo "débito menos crédito". A soma disto sobre todas as contas é sempre zero.
    pub fn efeito(&self) -> Centavos {
        // `match` compara com cada variante; o compilador exige que todas sejam cobertas. Se
        // um dia surgir um terceiro `Lado`, este código para de compilar até ser tratado.
        match self.lado {
            Lado::Debito => self.valor,
            Lado::Credito => -self.valor,
        }
    }
}

/// Por que um lançamento foi recusado. Um `enum` em vez de texto: quem chama pode decidir
/// o que fazer com cada caso, e o compilador avisa se surgir um caso novo não tratado.
///
/// Cada variante pode carregar dados próprios (um "enum com dados", ou tipo soma): o
/// `Desbalanceado` leva os dois totais, o `ValorNaoPositivo` leva a conta culpada.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ErroDeLancamento {
    /// Débitos e créditos não batem (ex.: débito de R$ 100,00 e crédito de R$ 10,00).
    Desbalanceado { debitos: Centavos, creditos: Centavos },
    /// Uma partida com valor zero ou negativo; o sinal tem de vir do lado, não do número.
    ValorNaoPositivo { conta: String },
    /// Um lançamento com uma partida só não tem contrapartida: o dinheiro viria do nada.
    MenosDeDuasPartidas,
    /// A soma dos valores não coube em `i64`.
    Estouro,
}

/// Texto legível de cada erro; é o que a demo imprime no cenário 3.
impl fmt::Display for ErroDeLancamento {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // `match self` com padrões que "desmontam" a variante: `{ debitos, creditos }` cria
        // variáveis com os dados de dentro dela.
        match self {
            Self::Desbalanceado { debitos, creditos } => write!(f, "desbalanceado: débitos {debitos}, créditos {creditos}"),
            Self::ValorNaoPositivo { conta } => write!(f, "valor não positivo na conta {conta}"),
            Self::MenosDeDuasPartidas => write!(f, "um lançamento precisa de pelo menos duas partidas"),
            Self::Estouro => write!(f, "estouro na soma dos valores"),
        }
    }
}

/// Marca o tipo como um erro padrão de Rust, para poder ser devolvido como
/// `Box<dyn std::error::Error>` (é o que o `main` da demo faz).
impl std::error::Error for ErroDeLancamento {}

// <regiao balanceado>
/// Um lançamento que JÁ foi validado. Os campos são privados e o único jeito de criar um é
/// [`LancamentoBalanceado::novo`], que confere as regras. Como o ledger só aceita este tipo,
/// um lançamento desbalanceado não compila como argumento de `Ledger::registrar`: ele
/// precisaria existir como `LancamentoBalanceado`, e não tem como.
///
/// É o padrão "parse, don't validate": em vez de validar e seguir com os mesmos dados
/// (e torcer para ninguém esquecer de validar), a validação devolve um tipo novo que carrega
/// a garantia consigo.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LancamentoBalanceado {
    descricao: String,
    referencia: String,
    partidas: Vec<Partida>,
}

impl LancamentoBalanceado {
    // `Result<T, E>` é "deu certo com T" (`Ok`) ou "deu errado com E" (`Err`). Em Rust o erro
    // faz parte do tipo de retorno: não há exceção escondida, e quem chama tem de tratar.
    // `partidas: Vec<Partida>` sem `&`: a função recebe a posse do vetor (ownership). Se ele
    // for válido, é guardado sem cópia dentro do lançamento; quem chamou não pode mais usá-lo.
    pub fn novo(descricao: &str, referencia: &str, partidas: Vec<Partida>) -> Result<Self, ErroDeLancamento> {
        if partidas.len() < 2 {
            return Err(ErroDeLancamento::MenosDeDuasPartidas);
        }
        let mut debitos = Centavos::ZERO;
        let mut creditos = Centavos::ZERO;
        // `&partidas`: percorre emprestando, sem tirar a posse; o vetor ainda é usado no fim.
        for p in &partidas {
            if !p.valor.eh_positivo() {
                return Err(ErroDeLancamento::ValorNaoPositivo { conta: p.conta.clone() });
            }
            // `ok_or(...)` transforma o Option da soma num Result (None vira Err(Estouro)), e
            // o `?` no fim devolve esse erro na hora para quem chamou `novo`; se for Ok, tira
            // o valor de dentro e segue.
            match p.lado {
                Lado::Debito => debitos = debitos.somar(p.valor).ok_or(ErroDeLancamento::Estouro)?,
                Lado::Credito => creditos = creditos.somar(p.valor).ok_or(ErroDeLancamento::Estouro)?,
            }
        }
        if debitos != creditos {
            return Err(ErroDeLancamento::Desbalanceado { debitos, creditos });
        }
        // Só aqui, com tudo conferido, o tipo validado passa a existir.
        Ok(LancamentoBalanceado { descricao: descricao.to_string(), referencia: referencia.to_string(), partidas })
    }
    // </regiao balanceado>

    /// Atalho para o caso mais comum, duas partidas de mesmo valor: balanceado por construção.
    /// Ainda passa por `novo`, então um valor zero ou negativo continua sendo recusado.
    pub fn simples(descricao: &str, referencia: &str, debitar: &str, creditar: &str, valor: Centavos) -> Result<Self, ErroDeLancamento> {
        Self::novo(descricao, referencia, vec![Partida::debito(debitar, valor), Partida::credito(creditar, valor)])
    }

    // Os três métodos abaixo devolvem empréstimos (`&[Partida]`, `&str`), não cópias: dá
    // para ler, mas não para alterar. Como não há método que altere, o lançamento continua
    // balanceado para sempre depois de criado.
    /// As partidas, só para leitura.
    pub fn partidas(&self) -> &[Partida] {
        &self.partidas
    }

    /// Texto livre ("pagamento", "depósito"); vai para o extrato e para o CSV.
    pub fn descricao(&self) -> &str {
        &self.descricao
    }

    /// O EndToEndId do pagamento (ex.: "E2EPG1"): o identificador que o banco também usa e
    /// que a reconciliação (exemplo 07) cruza com o extrato.
    pub fn referencia(&self) -> &str {
        &self.referencia
    }
}

#[cfg(test)]
mod testes {
    use super::*;

    /// Garante que débitos diferentes de créditos são recusados. Prova montando um débito de
    /// R$ 1,00 contra um crédito de R$ 0,90 e conferindo que o erro é `Desbalanceado`.
    #[test]
    fn recusa_desbalanceado() {
        let r = LancamentoBalanceado::novo("x", "r", vec![
            Partida::debito("a", Centavos::new(100)),
            Partida::credito("b", Centavos::new(90)),
        ]);
        // `matches!` confere só a forma do valor; `{ .. }` ignora os campos da variante.
        assert!(matches!(r, Err(ErroDeLancamento::Desbalanceado { .. })));
    }

    /// Garante que a regra é "soma dos débitos = soma dos créditos", e não "uma partida de
    /// cada lado": um débito contra dois créditos que somam o mesmo valor é aceito.
    #[test]
    fn aceita_varias_partidas_balanceadas() {
        // Um pagamento de R$ 100 com tarifa de R$ 2: três partidas, débitos = créditos.
        let r = LancamentoBalanceado::novo("pagamento com tarifa", "E2E1", vec![
            Partida::debito("clientes:ana", Centavos::new(10_200)),
            Partida::credito("bancos:aurora", Centavos::new(10_000)),
            Partida::credito("receitas:tarifas", Centavos::new(200)),
        ]);
        assert!(r.is_ok());
    }
}

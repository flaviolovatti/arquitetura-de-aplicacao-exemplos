//! Lançamentos contábeis e a regra de ouro da dupla entrada: em todo lançamento, a soma dos
//! débitos é igual à soma dos créditos. Dinheiro não aparece nem some; só muda de conta.

use crate::dinheiro::Centavos;
use std::fmt;

/// Lado de uma partida.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Lado {
    Debito,
    Credito,
}

/// Uma linha do lançamento: uma conta, um lado, um valor (sempre positivo).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Partida {
    pub conta: String,
    pub lado: Lado,
    pub valor: Centavos,
}

impl Partida {
    pub fn debito(conta: &str, valor: Centavos) -> Self {
        Partida { conta: conta.to_string(), lado: Lado::Debito, valor }
    }

    pub fn credito(conta: &str, valor: Centavos) -> Self {
        Partida { conta: conta.to_string(), lado: Lado::Credito, valor }
    }

    /// Efeito no saldo "débito menos crédito". A soma disto sobre todas as contas é sempre zero.
    pub fn efeito(&self) -> Centavos {
        match self.lado {
            Lado::Debito => self.valor,
            Lado::Credito => -self.valor,
        }
    }
}

/// Por que um lançamento foi recusado. Um `enum` em vez de texto: quem chama pode decidir
/// o que fazer com cada caso, e o compilador avisa se surgir um caso novo não tratado.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ErroDeLancamento {
    Desbalanceado { debitos: Centavos, creditos: Centavos },
    ValorNaoPositivo { conta: String },
    MenosDeDuasPartidas,
    Estouro,
}

impl fmt::Display for ErroDeLancamento {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Desbalanceado { debitos, creditos } => write!(f, "desbalanceado: débitos {debitos}, créditos {creditos}"),
            Self::ValorNaoPositivo { conta } => write!(f, "valor não positivo na conta {conta}"),
            Self::MenosDeDuasPartidas => write!(f, "um lançamento precisa de pelo menos duas partidas"),
            Self::Estouro => write!(f, "estouro na soma dos valores"),
        }
    }
}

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
    pub fn novo(descricao: &str, referencia: &str, partidas: Vec<Partida>) -> Result<Self, ErroDeLancamento> {
        if partidas.len() < 2 {
            return Err(ErroDeLancamento::MenosDeDuasPartidas);
        }
        let mut debitos = Centavos::ZERO;
        let mut creditos = Centavos::ZERO;
        for p in &partidas {
            if !p.valor.eh_positivo() {
                return Err(ErroDeLancamento::ValorNaoPositivo { conta: p.conta.clone() });
            }
            match p.lado {
                Lado::Debito => debitos = debitos.somar(p.valor).ok_or(ErroDeLancamento::Estouro)?,
                Lado::Credito => creditos = creditos.somar(p.valor).ok_or(ErroDeLancamento::Estouro)?,
            }
        }
        if debitos != creditos {
            return Err(ErroDeLancamento::Desbalanceado { debitos, creditos });
        }
        Ok(LancamentoBalanceado { descricao: descricao.to_string(), referencia: referencia.to_string(), partidas })
    }
    // </regiao balanceado>

    /// Atalho para o caso mais comum, duas partidas de mesmo valor: balanceado por construção.
    pub fn simples(descricao: &str, referencia: &str, debitar: &str, creditar: &str, valor: Centavos) -> Result<Self, ErroDeLancamento> {
        Self::novo(descricao, referencia, vec![Partida::debito(debitar, valor), Partida::credito(creditar, valor)])
    }

    pub fn partidas(&self) -> &[Partida] {
        &self.partidas
    }

    pub fn descricao(&self) -> &str {
        &self.descricao
    }

    pub fn referencia(&self) -> &str {
        &self.referencia
    }
}

#[cfg(test)]
mod testes {
    use super::*;

    #[test]
    fn recusa_desbalanceado() {
        let r = LancamentoBalanceado::novo("x", "r", vec![
            Partida::debito("a", Centavos::new(100)),
            Partida::credito("b", Centavos::new(90)),
        ]);
        assert!(matches!(r, Err(ErroDeLancamento::Desbalanceado { .. })));
    }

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

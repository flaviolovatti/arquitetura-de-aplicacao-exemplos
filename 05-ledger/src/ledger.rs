//! O agregado do ledger: recebe comandos, confere as regras contra o estado atual e, se tudo
//! estiver certo, emite eventos. O estado é sempre o resultado de aplicar os eventos em ordem.

use crate::armazem::{ArmazemDeEventos, ConflitoDeVersao};
use crate::dinheiro::Centavos;
use crate::eventos::{Evento, Natureza};
use crate::lancamento::{ErroDeLancamento, LancamentoBalanceado, Partida};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fmt;

#[derive(Debug, PartialEq, Eq)]
pub enum ErroDoLedger {
    ContaInexistente(String),
    ContaJaExiste(String),
    SaldoFicariaNegativo { conta: String, saldo_atual: Centavos, efeito: Centavos },
    Conflito(ConflitoDeVersao),
    Lancamento(ErroDeLancamento),
}

impl fmt::Display for ErroDoLedger {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::ContaInexistente(c) => write!(f, "conta inexistente: {c}"),
            Self::ContaJaExiste(c) => write!(f, "conta já existe: {c}"),
            Self::SaldoFicariaNegativo { conta, saldo_atual, efeito } => {
                write!(f, "{conta} ficaria negativa (saldo {saldo_atual}, movimento {efeito})")
            }
            Self::Conflito(c) => write!(f, "conflito de versão: esperava {}, atual {}", c.esperada, c.atual),
            Self::Lancamento(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for ErroDoLedger {}

impl From<ConflitoDeVersao> for ErroDoLedger {
    fn from(c: ConflitoDeVersao) -> Self {
        ErroDoLedger::Conflito(c)
    }
}

/// Resultado de um comando idempotente.
#[derive(Debug, PartialEq, Eq)]
pub enum Registro {
    Registrado,
    /// A mesma chave já tinha sido registrada: nada mudou (e não é erro).
    JaRegistrado,
}

/// Uma linha do extrato de uma conta (projeção de leitura).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDeExtrato {
    pub data: String,
    pub referencia: String,
    pub descricao: String,
    pub efeito: Centavos,
}

// <regiao estado>
/// O estado reconstruído a partir dos eventos. Nada aqui é gravado diretamente: se este
/// código mudar (uma projeção nova, um bug corrigido), basta reprocessar os eventos.
#[derive(Debug, Default, Clone)]
pub struct Estado {
    contas: HashMap<String, (Natureza, bool)>,
    /// Saldo bruto de cada conta como "débitos menos créditos".
    brutos: BTreeMap<String, Centavos>,
    chaves: HashSet<String>,
    extratos: HashMap<String, Vec<LinhaDeExtrato>>,
    versao: u64,
}

impl Estado {
    pub fn de_eventos(eventos: &[Evento]) -> Estado {
        let mut e = Estado::default();
        for ev in eventos {
            e.aplicar(ev);
        }
        e
    }

    /// Aplica um evento. Não valida nada: eventos são fatos, já aconteceram.
    pub fn aplicar(&mut self, ev: &Evento) {
        match ev {
            Evento::ContaAberta { conta, natureza, pode_ficar_negativa } => {
                self.contas.insert(conta.clone(), (*natureza, *pode_ficar_negativa));
                self.brutos.entry(conta.clone()).or_default();
            }
            Evento::LancamentoRegistrado { chave, data, descricao, referencia, partidas } => {
                self.chaves.insert(chave.clone());
                for p in partidas {
                    let bruto = self.brutos.entry(p.conta.clone()).or_default();
                    *bruto = bruto.somar(p.efeito()).unwrap_or(*bruto);
                    // Calcula antes: o borrow checker não deixa ler `self` enquanto `self.extratos` está emprestado para escrita.
                    let efeito = self.no_sentido_da_conta(&p.conta, p.efeito());
                    self.extratos.entry(p.conta.clone()).or_default().push(LinhaDeExtrato {
                        data: data.clone(),
                        referencia: referencia.clone(),
                        descricao: descricao.clone(),
                        efeito,
                    });
                }
            }
        }
        self.versao += 1;
    }
    // </regiao estado>

    pub fn decidir_abertura(&self, conta: &str, natureza: Natureza, pode_ficar_negativa: bool) -> Result<Vec<Evento>, ErroDoLedger> {
        if self.contas.contains_key(conta) {
            return Err(ErroDoLedger::ContaJaExiste(conta.to_string()));
        }
        Ok(vec![Evento::ContaAberta { conta: conta.to_string(), natureza, pode_ficar_negativa }])
    }

    // <regiao decidir>
    /// Decide um lançamento: devolve os eventos a gravar, `None` se a chave já foi vista
    /// (idempotência), ou o erro de regra. Não muda nada; quem grava é o `Ledger`.
    pub fn decidir_lancamento(&self, chave: &str, data: &str, l: &LancamentoBalanceado) -> Result<Option<Vec<Evento>>, ErroDoLedger> {
        if self.chaves.contains(chave) {
            return Ok(None);
        }
        for p in l.partidas() {
            let (_, pode_negativa) = self.contas.get(&p.conta).ok_or_else(|| ErroDoLedger::ContaInexistente(p.conta.clone()))?;
            let atual = self.saldo(&p.conta);
            let efeito = self.no_sentido_da_conta(&p.conta, p.efeito());
            let depois = atual.somar(efeito).ok_or(ErroDoLedger::Lancamento(ErroDeLancamento::Estouro))?;
            if !pode_negativa && depois.valor() < 0 {
                return Err(ErroDoLedger::SaldoFicariaNegativo { conta: p.conta.clone(), saldo_atual: atual, efeito });
            }
        }
        Ok(Some(vec![Evento::LancamentoRegistrado {
            chave: chave.to_string(),
            data: data.to_string(),
            descricao: l.descricao().to_string(),
            referencia: l.referencia().to_string(),
            partidas: l.partidas().to_vec(),
        }]))
    }
    // </regiao decidir>

    /// Saldo no sentido "natural" da conta: ativo = débitos − créditos; passivo e receita = créditos − débitos.
    pub fn saldo(&self, conta: &str) -> Centavos {
        let bruto = self.brutos.get(conta).copied().unwrap_or_default();
        self.no_sentido_da_conta(conta, bruto)
    }

    fn no_sentido_da_conta(&self, conta: &str, bruto: Centavos) -> Centavos {
        match self.contas.get(conta).map(|(n, _)| *n) {
            Some(Natureza::Passivo) | Some(Natureza::Receita) => -bruto,
            _ => bruto,
        }
    }

    /// A prova dos nove da dupla entrada: a soma dos saldos brutos de todas as contas é zero.
    pub fn soma_de_controle(&self) -> Centavos {
        self.brutos.values().fold(Centavos::ZERO, |acc, v| acc.somar(*v).unwrap_or(acc))
    }

    pub fn extrato(&self, conta: &str) -> &[LinhaDeExtrato] {
        self.extratos.get(conta).map(Vec::as_slice).unwrap_or(&[])
    }

    pub fn contas(&self) -> impl Iterator<Item = (&String, Centavos)> {
        self.brutos.keys().map(move |c| (c, self.saldo(c)))
    }

    pub fn versao(&self) -> u64 {
        self.versao
    }
}

/// O ledger: estado + armazém. Cada comando decide, grava com a versão lida e só então aplica.
pub struct Ledger<A: ArmazemDeEventos> {
    armazem: A,
    estado: Estado,
}

impl<A: ArmazemDeEventos> Ledger<A> {
    /// Carrega o ledger reprocessando todos os eventos do armazém (replay).
    pub fn carregar(armazem: A) -> Self {
        let estado = Estado::de_eventos(&armazem.ler_tudo());
        Ledger { armazem, estado }
    }

    pub fn abrir_conta(&mut self, conta: &str, natureza: Natureza, pode_ficar_negativa: bool) -> Result<(), ErroDoLedger> {
        let eventos = self.estado.decidir_abertura(conta, natureza, pode_ficar_negativa)?;
        self.gravar(eventos)
    }

    pub fn registrar(&mut self, chave: &str, data: &str, l: &LancamentoBalanceado) -> Result<Registro, ErroDoLedger> {
        match self.estado.decidir_lancamento(chave, data, l)? {
            None => Ok(Registro::JaRegistrado),
            Some(eventos) => self.gravar(eventos).map(|_| Registro::Registrado),
        }
    }

    fn gravar(&mut self, eventos: Vec<Evento>) -> Result<(), ErroDoLedger> {
        self.armazem.anexar(self.estado.versao(), &eventos)?;
        for e in &eventos {
            self.estado.aplicar(e);
        }
        Ok(())
    }

    pub fn estado(&self) -> &Estado {
        &self.estado
    }

    pub fn armazem(&self) -> &A {
        &self.armazem
    }

    /// Exporta, para a reconciliação (exemplo 07), as movimentações de uma conta de banco num dia.
    /// Formato CSV: data;referencia;descricao;valor_centavos (negativo = saída de dinheiro).
    pub fn exportar_csv(&self, conta_do_banco: &str, data: &str) -> String {
        let mut s = String::from("data;referencia;descricao;valor_centavos\n");
        for l in self.estado.extrato(conta_do_banco).iter().filter(|l| l.data == data) {
            s.push_str(&format!("{};{};{};{}\n", l.data, l.referencia, l.descricao, l.efeito.valor()));
        }
        s
    }
}

/// Partidas prontas para o caso de uso principal: o cliente paga alguém a partir de um banco.
/// Debita o passivo do cliente (devemos menos a ele) e credita o ativo do banco (saiu dinheiro).
pub fn pagamento(cliente: &str, banco: &str, valor: Centavos, tarifa: Centavos) -> Vec<Partida> {
    let mut ps = vec![
        Partida::debito(cliente, valor.somar(tarifa).unwrap_or(valor)),
        Partida::credito(banco, valor),
    ];
    if tarifa.eh_positivo() {
        ps.push(Partida::credito("receitas:tarifas", tarifa));
    }
    ps
}

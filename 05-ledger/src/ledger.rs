//! O agregado do ledger: recebe comandos, confere as regras contra o estado atual e, se tudo
//! estiver certo, emite eventos. O estado é sempre o resultado de aplicar os eventos em ordem.
//!
//! Papel no exemplo: é o centro. Usa `LancamentoBalanceado` (`lancamento.rs`) como entrada,
//! produz `Evento`s (`eventos.rs`), grava-os por um `ArmazemDeEventos` (`armazem.rs`) e
//! exporta o CSV que a reconciliação (exemplo 07) cruza com o extrato do banco.
//!
//! O ciclo de todo comando tem três passos, sempre nesta ordem:
//! 1. decidir: `Estado::decidir_*` olha o estado e devolve eventos ou um erro, sem mudar nada;
//! 2. gravar: o armazém anexa os eventos se a versão ainda for a que foi lida;
//! 3. aplicar: só então o estado em memória incorpora os eventos.
//!
//! Se aplicasse antes de gravar e a gravação falhasse, a memória mostraria um saldo que o
//! log não tem, e o próximo replay "desfaria" o lançamento sem ninguém perceber.

use crate::armazem::{ArmazemDeEventos, ConflitoDeVersao, ErroDoArmazem};
use crate::dinheiro::Centavos;
use crate::eventos::{Evento, Natureza};
use crate::lancamento::{ErroDeLancamento, LancamentoBalanceado, Partida};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fmt;

/// Tudo o que pode dar errado num comando do ledger. Variantes com dados (`SaldoFicariaNegativo`
/// leva a conta, o saldo e o movimento) para que a mensagem e quem chama saibam o porquê.
#[derive(Debug, PartialEq, Eq)]
pub enum ErroDoLedger {
    /// A partida cita uma conta que nunca foi aberta (provável erro de digitação no nome).
    ContaInexistente(String),
    /// Tentativa de abrir uma conta que já existe.
    ContaJaExiste(String),
    /// A conta não pode ficar negativa e o lançamento a deixaria abaixo de zero.
    SaldoFicariaNegativo { conta: String, saldo_atual: Centavos, efeito: Centavos },
    /// Outro comando gravou antes (ver `armazem.rs`). Quem chama relê e decide de novo.
    Conflito(ConflitoDeVersao),
    /// O armazém não conseguiu gravar no disco. Não adianta reler e repetir.
    Disco(String),
    /// O erro veio da validação do lançamento (ex.: estouro na soma).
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
            Self::Disco(m) => write!(f, "falha ao gravar eventos: {m}"),
            Self::Lancamento(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for ErroDoLedger {}

// `From` ensina a converter um tipo em outro. É o que permite ao `?` em `gravar` receber um
// `ErroDoArmazem` e devolvê-lo já embrulhado como `ErroDoLedger::Conflito` ou `::Disco`.
/// Converte o erro do armazém no erro do ledger, mantendo separados conflito e disco.
impl From<ErroDoArmazem> for ErroDoLedger {
    fn from(e: ErroDoArmazem) -> Self {
        match e {
            ErroDoArmazem::Conflito(c) => ErroDoLedger::Conflito(c),
            ErroDoArmazem::Disco(m) => ErroDoLedger::Disco(m),
        }
    }
}

/// Resultado de um comando idempotente.
#[derive(Debug, PartialEq, Eq)]
pub enum Registro {
    /// O lançamento era novo e foi gravado.
    Registrado,
    /// A mesma chave já tinha sido registrada: nada mudou (e não é erro).
    JaRegistrado,
}

/// Uma linha do extrato de uma conta (projeção de leitura).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinhaDeExtrato {
    /// Dia contábil, "AAAA-MM-DD".
    pub data: String,
    /// EndToEndId do pagamento (ou a referência do depósito).
    pub referencia: String,
    /// Texto livre do lançamento.
    pub descricao: String,
    /// Efeito no saldo da conta, no sentido natural dela: positivo aumenta o saldo. Para
    /// `bancos:aurora` (ativo), um pagamento aparece negativo: saiu dinheiro do banco.
    pub efeito: Centavos,
}

// <regiao estado>
/// O estado reconstruído a partir dos eventos. Nada aqui é gravado diretamente: se este
/// código mudar (uma projeção nova, um bug corrigido), basta reprocessar os eventos.
#[derive(Debug, Default, Clone)]
pub struct Estado {
    // Para cada conta aberta: a natureza e se pode ficar negativa. A tupla `(A, B)` é um
    // par de valores sem nome.
    contas: HashMap<String, (Natureza, bool)>,
    /// Saldo bruto de cada conta como "débitos menos créditos".
    // BTreeMap (ordenado pelo nome) em vez de HashMap: a listagem de contas sai sempre na
    // mesma ordem, e a saída da demo e os testes ficam estáveis.
    brutos: BTreeMap<String, Centavos>,
    // Chaves de idempotência já registradas.
    chaves: HashSet<String>,
    // Projeção de leitura: as linhas de extrato de cada conta, na ordem dos eventos.
    extratos: HashMap<String, Vec<LinhaDeExtrato>>,
    // Quantos eventos já foram aplicados; é a versão "lida" que vai para `anexar`.
    versao: u64,
}

impl Estado {
    /// Replay: parte do estado vazio e aplica cada evento, em ordem.
    pub fn de_eventos(eventos: &[Evento]) -> Estado {
        let mut e = Estado::default();
        for ev in eventos {
            e.aplicar(ev);
        }
        e
    }

    /// Aplica um evento. Não valida nada: eventos são fatos, já aconteceram.
    // `&mut self`: empréstimo exclusivo, com permissão de alterar o estado.
    pub fn aplicar(&mut self, ev: &Evento) {
        match ev {
            Evento::ContaAberta { conta, natureza, pode_ficar_negativa } => {
                // `clone()` faz uma cópia própria do texto: o evento continua dono do dele.
                self.contas.insert(conta.clone(), (*natureza, *pode_ficar_negativa));
                // `entry(...).or_default()`: pega o saldo da conta, criando com zero se não
                // existir. A conta aparece nas listagens mesmo antes do primeiro lançamento.
                self.brutos.entry(conta.clone()).or_default();
            }
            Evento::LancamentoRegistrado { chave, data, descricao, referencia, partidas } => {
                self.chaves.insert(chave.clone());
                for p in partidas {
                    let bruto = self.brutos.entry(p.conta.clone()).or_default();
                    // Se a soma estourasse, o saldo ficaria como estava. Na prática não
                    // acontece: `decidir_lancamento` já recusou qualquer estouro antes de
                    // gravar, e aqui não cabe erro porque o evento já é fato.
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

    /// Decide a abertura de uma conta: devolve o evento `ContaAberta`, ou `ContaJaExiste`.
    pub fn decidir_abertura(&self, conta: &str, natureza: Natureza, pode_ficar_negativa: bool) -> Result<Vec<Evento>, ErroDoLedger> {
        if self.contas.contains_key(conta) {
            return Err(ErroDoLedger::ContaJaExiste(conta.to_string()));
        }
        Ok(vec![Evento::ContaAberta { conta: conta.to_string(), natureza, pode_ficar_negativa }])
    }

    // <regiao decidir>
    /// Decide um lançamento: devolve os eventos a gravar, `None` se a chave já foi vista
    /// (idempotência), ou o erro de regra. Não muda nada; quem grava é o `Ledger`.
    // `&self` (e não `&mut self`): o compilador garante que decidir não altera o estado.
    // O tipo de retorno tem três saídas: Ok(Some(eventos)), Ok(None) e Err(erro).
    pub fn decidir_lancamento(&self, chave: &str, data: &str, l: &LancamentoBalanceado) -> Result<Option<Vec<Evento>>, ErroDoLedger> {
        // Idempotência vem primeiro: um evento duplicado (a saga repetindo o passo depois
        // de um timeout) responde "já registrado" mesmo que o saldo agora não desse mais.
        // A chave identifica a operação; o conteúdo não é comparado.
        if self.chaves.contains(chave) {
            return Ok(None);
        }
        // Cada partida é conferida contra o saldo atual da sua conta. Limite: se a mesma
        // conta aparecesse em duas partidas do mesmo lançamento, cada uma seria conferida
        // sozinha, e não a soma das duas.
        for p in l.partidas() {
            // `ok_or_else(|| ...)`: None vira Err com o erro montado só se precisar; o `?`
            // devolve esse erro para quem chamou.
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
        // `.copied()` tira o valor de dentro da referência (Centavos é Copy);
        // `unwrap_or_default()` usa zero para conta desconhecida.
        let bruto = self.brutos.get(conta).copied().unwrap_or_default();
        self.no_sentido_da_conta(conta, bruto)
    }

    /// Converte um valor "débito menos crédito" para o sentido natural da conta: troca o
    /// sinal para passivo e receita. Conta desconhecida é tratada como ativo (sem troca).
    fn no_sentido_da_conta(&self, conta: &str, bruto: Centavos) -> Centavos {
        match self.contas.get(conta).map(|(n, _)| *n) {
            // `|` num padrão: casa com qualquer uma das alternativas.
            Some(Natureza::Passivo) | Some(Natureza::Receita) => -bruto,
            _ => bruto,
        }
    }

    /// A prova dos nove da dupla entrada: a soma dos saldos brutos de todas as contas é zero.
    pub fn soma_de_controle(&self) -> Centavos {
        // `fold` percorre acumulando: começa em zero e soma cada saldo bruto.
        self.brutos.values().fold(Centavos::ZERO, |acc, v| acc.somar(*v).unwrap_or(acc))
    }

    /// As linhas de extrato de uma conta (vazio se ela não tiver movimento).
    // O `&[LinhaDeExtrato]` devolvido é um empréstimo dos dados de dentro do Estado: não há
    // cópia, e o compilador não deixa o Estado ser alterado enquanto alguém segura a fatia.
    pub fn extrato(&self, conta: &str) -> &[LinhaDeExtrato] {
        self.extratos.get(conta).map(Vec::as_slice).unwrap_or(&[])
    }

    /// Todas as contas com o saldo no sentido natural, em ordem alfabética.
    // `impl Iterator<...>`: devolve "algum iterador" sem nomear o tipo exato. `move` faz a
    // closure levar consigo a referência `self`, para poder calcular cada saldo depois.
    pub fn contas(&self) -> impl Iterator<Item = (&String, Centavos)> {
        self.brutos.keys().map(move |c| (c, self.saldo(c)))
    }

    /// Quantos eventos já foram aplicados.
    pub fn versao(&self) -> u64 {
        self.versao
    }
}

/// O ledger: estado + armazém. Cada comando decide, grava com a versão lida e só então aplica.
// `Ledger<A: ArmazemDeEventos>` é um tipo genérico: `A` é qualquer tipo que implemente a
// trait. O compilador gera uma versão do Ledger para cada armazém usado (EmMemoria, Arquivo),
// sem custo de chamada dinâmica.
pub struct Ledger<A: ArmazemDeEventos> {
    armazem: A,
    estado: Estado,
}

impl<A: ArmazemDeEventos> Ledger<A> {
    /// Carrega o ledger reprocessando todos os eventos do armazém (replay).
    // `armazem: A` sem `&`: o Ledger passa a ser o dono do armazém (ownership). Quem
    // chamou não consegue mais usá-lo por fora e gravar sem passar pelas regras.
    pub fn carregar(armazem: A) -> Self {
        let estado = Estado::de_eventos(&armazem.ler_tudo());
        Ledger { armazem, estado }
    }

    /// Abre uma conta. `pode_ficar_negativa` é falso para contas de cliente e de banco.
    pub fn abrir_conta(&mut self, conta: &str, natureza: Natureza, pode_ficar_negativa: bool) -> Result<(), ErroDoLedger> {
        let eventos = self.estado.decidir_abertura(conta, natureza, pode_ficar_negativa)?;
        self.gravar(eventos)
    }

    /// Registra um lançamento, de forma idempotente pela `chave`.
    ///
    /// O parâmetro é `&LancamentoBalanceado`, e não uma lista de partidas: é aqui que o
    /// "parse, don't validate" fecha a porta para lançamentos desbalanceados.
    pub fn registrar(&mut self, chave: &str, data: &str, l: &LancamentoBalanceado) -> Result<Registro, ErroDoLedger> {
        match self.estado.decidir_lancamento(chave, data, l)? {
            None => Ok(Registro::JaRegistrado),
            Some(eventos) => self.gravar(eventos).map(|_| Registro::Registrado),
        }
    }

    /// Grava com a versão que o estado em memória leu e, só se deu certo, aplica.
    fn gravar(&mut self, eventos: Vec<Evento>) -> Result<(), ErroDoLedger> {
        // O `?` devolve o `ErroDoArmazem` já convertido em `ErroDoLedger` (pelo `From`
        // acima) e sai antes de aplicar: o estado em memória fica igual ao log.
        self.armazem.anexar(self.estado.versao(), &eventos)?;
        for e in &eventos {
            self.estado.aplicar(e);
        }
        Ok(())
    }

    /// O estado atual, só para leitura.
    pub fn estado(&self) -> &Estado {
        &self.estado
    }

    /// O armazém, só para leitura (os testes e a demo consultam a versão e os eventos).
    pub fn armazem(&self) -> &A {
        &self.armazem
    }

    /// Exporta, para a reconciliação (exemplo 07), as movimentações de uma conta de banco num dia.
    /// Formato CSV: data;referencia;descricao;valor_centavos (negativo = saída de dinheiro).
    ///
    /// O valor é o efeito no sentido da conta do banco (um ativo): um depósito entra positivo
    /// e um pagamento sai negativo, o mesmo sinal que o extrato do banco usa. A descrição não
    /// é escapada: um `;` dentro dela quebraria a coluna.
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
///
/// Com tarifa, são três partidas: o cliente é debitado do valor mais a tarifa, o banco é
/// creditado só do valor e a diferença vai para `receitas:tarifas`. Ex.: pagamento de R$ 49,90
/// com tarifa de R$ 1,50 debita R$ 51,40 da Ana.
pub fn pagamento(cliente: &str, banco: &str, valor: Centavos, tarifa: Centavos) -> Vec<Partida> {
    // Se `valor + tarifa` estourasse, o débito ficaria só com `valor` e o lançamento não
    // fecharia: `LancamentoBalanceado::novo` o recusaria como desbalanceado.
    let mut ps = vec![
        Partida::debito(cliente, valor.somar(tarifa).unwrap_or(valor)),
        Partida::credito(banco, valor),
    ];
    if tarifa.eh_positivo() {
        ps.push(Partida::credito("receitas:tarifas", tarifa));
    }
    ps
}

//! Testes baseados em propriedades, escritos à mão.
//!
//! Em vez de "este exemplo dá este resultado", cada teste afirma uma propriedade que vale para
//! QUALQUER sequência de operações, e gera centenas de sequências aleatórias para tentar
//! quebrá-la. É o que o crate `proptest` faz, com uma vantagem: quando acha uma falha, ele
//! encolhe (shrink) o exemplo até o menor caso que ainda falha. Aqui, para não ter dependência,
//! imprimimos a semente: rodar de novo com a mesma semente reproduz a falha.

use ledger::armazem::{ArmazemDeEventos, EmMemoria};
use ledger::dinheiro::Centavos;
use ledger::eventos::Natureza;
use ledger::lancamento::LancamentoBalanceado;
use ledger::ledger::{Estado, Ledger, pagamento};

/// Gerador pseudoaleatório xorshift64*: pequeno, determinístico e bom o bastante para testes.
struct Sorteio(u64);

impl Sorteio {
    fn proximo(&mut self) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }
    fn ate(&mut self, n: u64) -> u64 {
        self.proximo() % n
    }
}

const CLIENTES: [&str; 3] = ["clientes:ana", "clientes:bruno", "clientes:carla"];

fn ledger_com_contas() -> Ledger<EmMemoria> {
    let mut l = Ledger::carregar(EmMemoria::default());
    l.abrir_conta("bancos:aurora", Natureza::Ativo, false).expect("abrir");
    l.abrir_conta("receitas:tarifas", Natureza::Receita, false).expect("abrir");
    for c in CLIENTES {
        l.abrir_conta(c, Natureza::Passivo, false).expect("abrir");
    }
    l
}

/// Aplica uma sequência aleatória de depósitos, pagamentos (alguns repetidos) e pagamentos
/// grandes demais. Erros de regra são esperados e ignorados; o que interessa é o estado final.
fn operacoes_aleatorias(l: &mut Ledger<EmMemoria>, s: &mut Sorteio, n: usize) {
    for i in 0..n {
        let cliente = CLIENTES[s.ate(3) as usize];
        let valor = Centavos::new(1 + s.ate(50_000) as i64);
        let chave = if s.ate(10) == 0 && i > 0 { format!("op-{}", s.ate(i as u64)) } else { format!("op-{i}") };
        let lanc = if s.ate(3) == 0 {
            LancamentoBalanceado::simples("depósito", &chave, "bancos:aurora", cliente, valor)
        } else {
            LancamentoBalanceado::novo("pagamento", &chave, pagamento(cliente, "bancos:aurora", valor, Centavos::new(s.ate(300) as i64)))
        };
        if let Ok(lanc) = lanc {
            let _ = l.registrar(&chave, "2027-01-04", &lanc);
        }
    }
}

#[test]
fn a_soma_de_controle_e_sempre_zero() {
    for semente in 1..=300u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 60);
        assert_eq!(l.estado().soma_de_controle(), Centavos::ZERO, "semente {semente}");
    }
}

#[test]
fn nenhuma_conta_de_cliente_fica_negativa() {
    for semente in 1..=300u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 60);
        for c in CLIENTES {
            assert!(l.estado().saldo(c).valor() >= 0, "semente {semente}: {c} negativa");
        }
    }
}

#[test]
fn reprocessar_os_eventos_da_o_mesmo_estado() {
    for semente in 1..=100u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 60);
        let replay = Estado::de_eventos(&l.armazem().ler_tudo());
        let original: Vec<_> = l.estado().contas().map(|(c, v)| (c.clone(), v)).collect();
        let reconstruido: Vec<_> = replay.contas().map(|(c, v)| (c.clone(), v)).collect();
        assert_eq!(original, reconstruido, "semente {semente}");
    }
}

#[test]
fn registrar_duas_vezes_e_o_mesmo_que_uma() {
    for semente in 1..=100u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 30);
        let antes = l.armazem().versao();
        let dep = LancamentoBalanceado::simples("depósito", "R", "bancos:aurora", "clientes:ana", Centavos::new(100)).expect("ok");
        l.registrar("fixa", "2027-01-04", &dep).expect("primeira");
        l.registrar("fixa", "2027-01-04", &dep).expect("segunda");
        assert_eq!(l.armazem().versao(), antes + 1, "semente {semente}");
    }
}

//! Testes baseados em propriedades, escritos à mão.
//!
//! Em vez de "este exemplo dá este resultado", cada teste afirma uma propriedade que vale para
//! QUALQUER sequência de operações, e gera centenas de sequências aleatórias para tentar
//! quebrá-la. É o que o crate `proptest` faz, com uma vantagem: quando acha uma falha, ele
//! encolhe (shrink) o exemplo até o menor caso que ainda falha. Aqui, para não ter dependência,
//! imprimimos a semente: rodar de novo com a mesma semente reproduz a falha.
//!
//! Papel no exemplo: arquivos em `tests/` são testes de integração; o Cargo compila cada um
//! como um programa separado que só enxerga a API pública do crate `ledger` (o que `lib.rs`
//! exporta com `pub`). Os testes unitários ficam nos próprios módulos, em `mod testes`.

use ledger::armazem::{ArmazemDeEventos, EmMemoria};
use ledger::dinheiro::Centavos;
use ledger::eventos::Natureza;
use ledger::lancamento::LancamentoBalanceado;
use ledger::ledger::{Estado, Ledger, pagamento};

/// Gerador pseudoaleatório xorshift64*: pequeno, determinístico e bom o bastante para testes.
///
/// Determinístico quer dizer: a mesma semente gera sempre a mesma sequência. É isso que
/// torna uma falha reproduzível. A semente não pode ser 0 (o estado ficaria preso em zero);
/// por isso os testes começam em 1.
struct Sorteio(u64);

impl Sorteio {
    /// O próximo número da sequência.
    fn proximo(&mut self) -> u64 {
        // Os deslocamentos 12, 25 e 27 e o multiplicador são as constantes publicadas do
        // xorshift64*; trocá-los pioraria a qualidade da sequência.
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        // `wrapping_mul`: multiplicação que dá a volta de propósito no estouro (aqui é o
        // comportamento desejado, ao contrário do dinheiro em `Centavos`).
        self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }
    /// Um número de 0 a `n - 1`.
    fn ate(&mut self, n: u64) -> u64 {
        self.proximo() % n
    }
}

const CLIENTES: [&str; 3] = ["clientes:ana", "clientes:bruno", "clientes:carla"];

/// Um ledger em memória com o banco, a conta de tarifas e os três clientes abertos, todos
/// proibidos de ficar negativos.
fn ledger_com_contas() -> Ledger<EmMemoria> {
    let mut l = Ledger::carregar(EmMemoria::default());
    // `expect`: em teste, se der erro aqui o teste falha com esta mensagem. (O lint do
    // workspace só avisa contra `unwrap`, que falharia sem uma mensagem própria.)
    l.abrir_conta("bancos:aurora", Natureza::Ativo, false).expect("abrir");
    l.abrir_conta("receitas:tarifas", Natureza::Receita, false).expect("abrir");
    for c in CLIENTES {
        l.abrir_conta(c, Natureza::Passivo, false).expect("abrir");
    }
    l
}

/// Aplica uma sequência aleatória de depósitos, pagamentos (alguns repetidos) e pagamentos
/// grandes demais. Erros de regra são esperados e ignorados; o que interessa é o estado final.
// `&mut Ledger<...>`: empresta o ledger com permissão de alterar; ao fim da função, o
// chamador volta a ser o único com acesso a ele.
fn operacoes_aleatorias(l: &mut Ledger<EmMemoria>, s: &mut Sorteio, n: usize) {
    for i in 0..n {
        let cliente = CLIENTES[s.ate(3) as usize];
        // De R$ 0,01 a R$ 500,00: grande o bastante para que muitos pagamentos estourem o
        // saldo e sejam recusados.
        let valor = Centavos::new(1 + s.ate(50_000) as i64);
        // Em 1 de cada 10 operações, reusa a chave de uma operação anterior: simula um
        // evento duplicado, que tem de dar `JaRegistrado` e não mexer em nada.
        let chave = if s.ate(10) == 0 && i > 0 { format!("op-{}", s.ate(i as u64)) } else { format!("op-{i}") };
        // Um terço depósitos, dois terços pagamentos com tarifa de até R$ 2,99.
        let lanc = if s.ate(3) == 0 {
            LancamentoBalanceado::simples("depósito", &chave, "bancos:aurora", cliente, valor)
        } else {
            LancamentoBalanceado::novo("pagamento", &chave, pagamento(cliente, "bancos:aurora", valor, Centavos::new(s.ate(300) as i64)))
        };
        if let Ok(lanc) = lanc {
            // `let _ =`: o resultado (inclusive os erros de saldo) é descartado de propósito.
            let _ = l.registrar(&chave, "2027-01-04", &lanc);
        }
    }
}

/// Garante a regra de ouro da dupla entrada: depois de qualquer sequência de operações, a
/// soma de "débitos menos créditos" de todas as contas é zero. Prova com 300 sequências
/// aleatórias de 60 operações; se falhar, a mensagem diz a semente para reproduzir.
#[test]
fn a_soma_de_controle_e_sempre_zero() {
    for semente in 1..=300u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 60);
        assert_eq!(l.estado().soma_de_controle(), Centavos::ZERO, "semente {semente}");
    }
}

/// Garante que a regra de saldo não tem brecha: nenhuma conta de cliente termina negativa,
/// por mais pagamentos grandes que a sequência tente. Prova conferindo os três clientes ao
/// fim de 300 sequências aleatórias.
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

/// Garante a base do event sourcing: o estado é só função dos eventos. Prova comparando os
/// saldos do ledger em uso com os de um `Estado` novo reconstruído só a partir do log.
#[test]
fn reprocessar_os_eventos_da_o_mesmo_estado() {
    for semente in 1..=100u64 {
        let mut s = Sorteio(semente);
        let mut l = ledger_com_contas();
        operacoes_aleatorias(&mut l, &mut s, 60);
        let replay = Estado::de_eventos(&l.armazem().ler_tudo());
        // `Vec<_>`: o `_` deixa o compilador deduzir o tipo dos elementos.
        let original: Vec<_> = l.estado().contas().map(|(c, v)| (c.clone(), v)).collect();
        let reconstruido: Vec<_> = replay.contas().map(|(c, v)| (c.clone(), v)).collect();
        assert_eq!(original, reconstruido, "semente {semente}");
    }
}

/// Garante a idempotência: registrar duas vezes com a mesma chave grava um evento só. Prova
/// medindo a versão do armazém antes e depois das duas chamadas (tem de crescer 1).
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

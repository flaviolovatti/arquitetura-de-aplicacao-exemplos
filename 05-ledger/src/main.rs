//! Demo do ledger: `cargo run -p ledger`

use ledger::armazem::{ArmazemDeEventos, Arquivo, EmMemoria};
use ledger::dinheiro::Centavos;
use ledger::eventos::Natureza;
use ledger::lancamento::{LancamentoBalanceado, Partida};
use ledger::ledger::{Estado, Ledger, pagamento};

const DIA: &str = "2027-01-04";

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let caminho = std::env::temp_dir().join("ledger-demo.eventos");
    let _ = std::fs::remove_file(&caminho);
    let mut l = Ledger::carregar(Arquivo::abrir(&caminho)?);

    titulo("1. Abrindo contas e registrando o depósito inicial da Ana");
    l.abrir_conta("bancos:aurora", Natureza::Ativo, false)?;
    l.abrir_conta("clientes:ana", Natureza::Passivo, false)?;
    l.abrir_conta("receitas:tarifas", Natureza::Receita, false)?;
    let deposito = LancamentoBalanceado::simples("depósito", "DEP-1", "bancos:aurora", "clientes:ana", Centavos::new(150_000))?;
    l.registrar("dep-1", DIA, &deposito)?;
    saldos(l.estado());

    titulo("2. Três pagamentos, um deles com tarifa de R$ 1,50");
    for (chave, e2e, valor, tarifa) in [("pg-1", "E2EPG1", 12_000, 0), ("pg-2", "E2EPG2", 4_990, 150), ("pg-3", "E2EPG3", 30_000, 0)] {
        let lanc = LancamentoBalanceado::novo("pagamento", e2e, pagamento("clientes:ana", "bancos:aurora", Centavos::new(valor), Centavos::new(tarifa)))?;
        l.registrar(chave, DIA, &lanc)?;
    }
    saldos(l.estado());

    titulo("3. Um lançamento desbalanceado");
    let r = LancamentoBalanceado::novo("erro de digitação", "X", vec![
        Partida::debito("clientes:ana", Centavos::new(10_000)),
        Partida::credito("bancos:aurora", Centavos::new(1_000)),
    ]);
    println!("  {:?}", r.err().map(|e| e.to_string()));
    println!("  (e não há como passá-lo ao ledger: registrar() só aceita LancamentoBalanceado, que só nasce validado)");

    titulo("4. O mesmo pagamento registrado de novo (mesma chave, por exemplo um evento duplicado)");
    let repetido = LancamentoBalanceado::novo("pagamento", "E2EPG1", pagamento("clientes:ana", "bancos:aurora", Centavos::new(12_000), Centavos::ZERO))?;
    println!("  {:?}; saldo da Ana continua {}", l.registrar("pg-1", DIA, &repetido)?, l.estado().saldo("clientes:ana"));

    titulo("5. Pagamento maior que o saldo");
    let grande = LancamentoBalanceado::novo("pagamento", "E2EPG9", pagamento("clientes:ana", "bancos:aurora", Centavos::new(500_000), Centavos::ZERO))?;
    println!("  {}", l.registrar("pg-9", DIA, &grande).err().map(|e| e.to_string()).unwrap_or_default());

    titulo("6. Dois processos leem a mesma versão e tentam gastar R$ 900,00 cada (saldo da Ana: R$ 1.018,60)");
    concorrencia()?;

    titulo("7. Reconstruindo tudo a partir do arquivo de eventos (replay)");
    let versao = l.armazem().versao();
    drop(l);
    let recarregado = Ledger::carregar(Arquivo::abrir(&caminho)?);
    println!("  {versao} eventos em {}", caminho.display());
    saldos(recarregado.estado());
    println!("  soma de controle (débitos − créditos de todas as contas): {}", recarregado.estado().soma_de_controle());

    titulo("8. Exportação para a reconciliação (exemplo 07)");
    print!("{}", recarregado.exportar_csv("bancos:aurora", DIA));
    Ok(())
}

fn concorrencia() -> Result<(), Box<dyn std::error::Error>> {
    let mut armazem = EmMemoria::default();
    let mut base = Estado::default();
    for ev in base.decidir_abertura("bancos:aurora", Natureza::Ativo, false)?
        .into_iter()
        .chain(base.decidir_abertura("clientes:ana", Natureza::Passivo, false)?)
    {
        armazem.anexar(base.versao(), std::slice::from_ref(&ev))?;
        base.aplicar(&ev);
    }
    let dep = LancamentoBalanceado::simples("depósito", "D", "bancos:aurora", "clientes:ana", Centavos::new(101_860))?;
    let evs = base.decidir_lancamento("d", DIA, &dep)?.unwrap_or_default();
    armazem.anexar(base.versao(), &evs)?;

    // Os dois processos carregam o mesmo estado (mesma versão).
    let processo_a = Estado::de_eventos(&armazem.ler_tudo());
    let processo_b = Estado::de_eventos(&armazem.ler_tudo());
    let gasto = |e2e: &str| LancamentoBalanceado::simples("pagamento", e2e, "clientes:ana", "bancos:aurora", Centavos::new(90_000));

    let eventos_a = processo_a.decidir_lancamento("a", DIA, &gasto("E2EA")?)?.unwrap_or_default();
    let eventos_b = processo_b.decidir_lancamento("b", DIA, &gasto("E2EB")?)?.unwrap_or_default();
    println!("  as duas checagens de saldo passaram, cada processo olhando a sua cópia do estado");
    println!("  A grava: {:?}", armazem.anexar(processo_a.versao(), &eventos_a).map(|v| format!("ok, versão {v}")));
    println!("  B grava: {:?}", armazem.anexar(processo_b.versao(), &eventos_b).map(|v| format!("ok, versão {v}")));
    let relido = Estado::de_eventos(&armazem.ler_tudo());
    println!("  B relê e decide de novo: {}", relido.decidir_lancamento("b", DIA, &gasto("E2EB")?).err().map(|e| e.to_string()).unwrap_or_default());
    Ok(())
}

fn saldos(e: &Estado) {
    for (conta, saldo) in e.contas() {
        println!("  {conta:<18} {saldo:>14}");
    }
}

fn titulo(t: &str) {
    println!("\n{t}");
}

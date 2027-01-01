//! Demo do ledger: `cargo run -p ledger`
//!
//! Papel no exemplo: é o roteiro que a página `docs/05-ledger.html` mostra, em oito cenários
//! numerados. Usa a biblioteca (`lib.rs` e módulos) como um cliente de fora usaria. Os
//! cenários 1 a 5 e 7 a 8 gravam num arquivo de eventos na pasta temporária (`Arquivo`, em
//! `armazem.rs`); o 6 usa um armazém em memória para encenar dois processos concorrentes.

use ledger::armazem::{ArmazemDeEventos, Arquivo, EmMemoria};
use ledger::dinheiro::Centavos;
use ledger::eventos::Natureza;
use ledger::lancamento::{LancamentoBalanceado, Partida};
use ledger::ledger::{Estado, Ledger, pagamento};

/// O dia contábil de todos os lançamentos da demo (o mesmo dia do extrato do exemplo 07).
const DIA: &str = "2027-01-04";

// `Result<(), Box<dyn std::error::Error>>`: o main pode falhar com "qualquer tipo de erro"
// (`dyn Error` aceita qualquer tipo que implemente a trait Error; `Box` o guarda no heap).
// Por isso o `?` funciona aqui com erros de tipos diferentes: de disco, de lançamento e do
// ledger. Se algum `?` disparar, o programa termina mostrando o erro.
/// Roda os oito cenários em sequência, imprimindo o resultado de cada um.
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let caminho = std::env::temp_dir().join("ledger-demo.eventos");
    // `let _ =` descarta o resultado de propósito: se o arquivo não existir, tudo bem.
    // Apagar antes garante que toda execução começa do zero (e a saída é sempre igual).
    let _ = std::fs::remove_file(&caminho);
    // `let mut`: em Rust, variáveis são imutáveis por padrão; `mut` permite alterar.
    let mut l = Ledger::carregar(Arquivo::abrir(&caminho)?);

    titulo("1. Abrindo contas e registrando o depósito inicial da Ana");
    // O banco é ativo (o dinheiro que a plataforma tem lá); a Ana é passivo (o que a
    // plataforma deve a ela); tarifas são receita. Nenhuma pode ficar negativa.
    l.abrir_conta("bancos:aurora", Natureza::Ativo, false)?;
    l.abrir_conta("clientes:ana", Natureza::Passivo, false)?;
    l.abrir_conta("receitas:tarifas", Natureza::Receita, false)?;
    // Depósito: debita o banco (entrou dinheiro) e credita a Ana (passamos a dever a ela).
    let deposito = LancamentoBalanceado::simples("depósito", "DEP-1", "bancos:aurora", "clientes:ana", Centavos::new(150_000))?;
    l.registrar("dep-1", DIA, &deposito)?;
    saldos(l.estado());

    titulo("2. Três pagamentos, um deles com tarifa de R$ 1,50");
    // Um array de tuplas, desmontado direto no `for`: cada volta recebe chave, EndToEndId,
    // valor e tarifa em centavos.
    for (chave, e2e, valor, tarifa) in [("pg-1", "E2EPG1", 12_000, 0), ("pg-2", "E2EPG2", 4_990, 150), ("pg-3", "E2EPG3", 30_000, 0)] {
        let lanc = LancamentoBalanceado::novo("pagamento", e2e, pagamento("clientes:ana", "bancos:aurora", Centavos::new(valor), Centavos::new(tarifa)))?;
        l.registrar(chave, DIA, &lanc)?;
    }
    saldos(l.estado());

    titulo("3. Um lançamento desbalanceado");
    // Sem `?` aqui: queremos ver o erro, não terminar o programa. `r.err()` pega o Err
    // (se houver) como Option, e `.map(|e| e.to_string())` o transforma em texto.
    let r = LancamentoBalanceado::novo("erro de digitação", "X", vec![
        Partida::debito("clientes:ana", Centavos::new(10_000)),
        Partida::credito("bancos:aurora", Centavos::new(1_000)),
    ]);
    println!("  {:?}", r.err().map(|e| e.to_string()));
    println!("  (e não há como passá-lo ao ledger: registrar() só aceita LancamentoBalanceado, que só nasce validado)");

    titulo("4. O mesmo pagamento registrado de novo (mesma chave, por exemplo um evento duplicado)");
    // Mesma chave "pg-1" do cenário 2: o ledger responde JaRegistrado e não grava nada.
    let repetido = LancamentoBalanceado::novo("pagamento", "E2EPG1", pagamento("clientes:ana", "bancos:aurora", Centavos::new(12_000), Centavos::ZERO))?;
    println!("  {:?}; saldo da Ana continua {}", l.registrar("pg-1", DIA, &repetido)?, l.estado().saldo("clientes:ana"));

    titulo("5. Pagamento maior que o saldo");
    // R$ 5.000,00 com R$ 1.028,60 de saldo: o lançamento é balanceado (passa pelo tipo),
    // mas a regra de saldo do ledger o recusa.
    let grande = LancamentoBalanceado::novo("pagamento", "E2EPG9", pagamento("clientes:ana", "bancos:aurora", Centavos::new(500_000), Centavos::ZERO))?;
    println!("  {}", l.registrar("pg-9", DIA, &grande).err().map(|e| e.to_string()).unwrap_or_default());

    titulo("6. Dois processos leem a mesma versão e tentam gastar R$ 900,00 cada (saldo da Ana: R$ 1.018,60)");
    concorrencia()?;

    titulo("7. Reconstruindo tudo a partir do arquivo de eventos (replay)");
    // 7 eventos: 3 aberturas de conta, 1 depósito e 3 pagamentos. O repetido (4) e o
    // recusado (5) não geraram evento nenhum.
    let versao = l.armazem().versao();
    // `drop(l)`: descarta o ledger agora (e o armazém que ele possui). O que vem a seguir
    // lê só o arquivo, como um processo novo faria depois de reiniciar.
    drop(l);
    let recarregado = Ledger::carregar(Arquivo::abrir(&caminho)?);
    println!("  {versao} eventos em {}", caminho.display());
    saldos(recarregado.estado());
    println!("  soma de controle (débitos − créditos de todas as contas): {}", recarregado.estado().soma_de_controle());

    titulo("8. Exportação para a reconciliação (exemplo 07)");
    print!("{}", recarregado.exportar_csv("bancos:aurora", DIA));
    Ok(())
}

/// Cenário 6: dois processos leem a mesma versão do log e cada um decide gastar R$ 900,00.
/// As duas decisões passam (cada um olha a sua cópia do estado), mas só a primeira gravação
/// entra; a segunda recebe `ConflitoDeVersao`, relê e desta vez é recusada por saldo.
///
/// Usa `Estado` e o armazém diretamente, sem o `Ledger`, para deixar visíveis os três
/// passos (decidir, gravar, reler) que o `Ledger` normalmente esconde.
fn concorrencia() -> Result<(), Box<dyn std::error::Error>> {
    let mut armazem = EmMemoria::default();
    let mut base = Estado::default();
    // Prepara o log: duas aberturas de conta (versões 1 e 2), gravadas uma a uma. `chain`
    // junta os eventos das duas decisões num só iterador; `from_ref` trata um evento como
    // uma fatia de tamanho 1, que é o que `anexar` pede.
    for ev in base.decidir_abertura("bancos:aurora", Natureza::Ativo, false)?
        .into_iter()
        .chain(base.decidir_abertura("clientes:ana", Natureza::Passivo, false)?)
    {
        armazem.anexar(base.versao(), std::slice::from_ref(&ev))?;
        base.aplicar(&ev);
    }
    // Depósito de R$ 1.018,60 (versão 3): um saldo em que um gasto de R$ 900,00 cabe, mas
    // dois não (juntos dariam R$ 1.800,00).
    let dep = LancamentoBalanceado::simples("depósito", "D", "bancos:aurora", "clientes:ana", Centavos::new(101_860))?;
    let evs = base.decidir_lancamento("d", DIA, &dep)?.unwrap_or_default();
    armazem.anexar(base.versao(), &evs)?;

    // Os dois processos carregam o mesmo estado (mesma versão).
    let processo_a = Estado::de_eventos(&armazem.ler_tudo());
    let processo_b = Estado::de_eventos(&armazem.ler_tudo());
    // Closure (função anônima) que monta o lançamento de R$ 900,00 com o EndToEndId dado.
    let gasto = |e2e: &str| LancamentoBalanceado::simples("pagamento", e2e, "clientes:ana", "bancos:aurora", Centavos::new(90_000));

    // As duas decisões olham a versão 3 e veem R$ 1.018,60: ambas aprovam.
    let eventos_a = processo_a.decidir_lancamento("a", DIA, &gasto("E2EA")?)?.unwrap_or_default();
    let eventos_b = processo_b.decidir_lancamento("b", DIA, &gasto("E2EB")?)?.unwrap_or_default();
    println!("  as duas checagens de saldo passaram, cada processo olhando a sua cópia do estado");
    // A grava esperando a versão 3 e consegue (log vai a 4). B também espera 3, mas a atual
    // já é 4: recebe o conflito. Sem essa conferência, os dois gastos entrariam e a Ana
    // ficaria com -R$ 781,40.
    println!("  A grava: {:?}", armazem.anexar(processo_a.versao(), &eventos_a).map(|v| format!("ok, versão {v}")));
    println!("  B grava: {:?}", armazem.anexar(processo_b.versao(), &eventos_b).map(|v| format!("ok, versão {v}")));
    // O que B faz ao perder: relê o log (agora com o gasto de A) e decide de novo.
    let relido = Estado::de_eventos(&armazem.ler_tudo());
    println!("  B relê e decide de novo: {}", relido.decidir_lancamento("b", DIA, &gasto("E2EB")?).err().map(|e| e.to_string()).unwrap_or_default());
    Ok(())
}

/// Imprime cada conta com o saldo no sentido natural dela.
fn saldos(e: &Estado) {
    for (conta, saldo) in e.contas() {
        // `{conta:<18}` alinha à esquerda em 18 colunas; `{saldo:>14}` à direita em 14.
        println!("  {conta:<18} {saldo:>14}");
    }
}

/// Imprime o título de um cenário com uma linha em branco antes.
fn titulo(t: &str) {
    println!("\n{t}");
}

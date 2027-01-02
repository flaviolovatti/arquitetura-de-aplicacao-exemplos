//! O algoritmo de conciliação, em etapas da mais confiável para a menos confiável.
//! Cada etapa só olha o que as anteriores deixaram sem par.
//!
//! Recebe as linhas do banco (módulo `camt053`) e as do ledger (módulo `ledger_csv`) e devolve
//! um `Resultado` para cada par encontrado e para cada linha que ficou sozinha. Quem imprime o
//! relatório é main.rs; quem confere as contagens com os dados de exemplo é o teste em `tests/`.
//!
//! A ordem das etapas é a decisão central: exata (pela referência), tolerante (valor e data
//! próxima) e em lote (soma de vários lançamentos). Uma etapa fraca rodando primeiro casaria
//! pares errados, por exemplo dois pagamentos de R$ 50,00 no mesmo dia, e tiraria do jogo a
//! linha que a etapa exata teria casado com certeza.

// `crate::` é a raiz desta biblioteca (lib.rs); daqui se importa de outros módulos do crate.
use crate::camt053::LinhaDoExtrato;
use crate::dias;
use crate::ledger_csv::LinhaDoLedger;
use std::collections::HashMap;

/// Como um par foi encontrado. A etapa fica registrada porque um par "tolerante" merece
/// menos confiança que um par "exato", e o relatório precisa mostrar isso.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Etapa {
    /// Mesma referência ponta a ponta (EndToEndId) e mesmo valor.
    Exata,
    /// Sem referência em comum, mas mesmo valor e data com até 1 dia de diferença.
    Tolerante,
    /// Uma linha do banco que é a soma de várias do ledger (liquidação em lote).
    MuitosParaUm,
}

/// O que aconteceu com cada linha: um enum com cinco formas, cada uma com os dados que
/// fazem sentido para ela. Um par conciliado tem as duas pontas; "só no banco" tem só a linha
/// do banco. Não existe como montar um `SoNoBanco` com linha do ledger: o tipo impede.
/// O relatório (main.rs) faz `match` sobre isto e o compilador garante que nenhum caso fica
/// sem tratamento. Todos menos `Conciliado` são pendências.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Resultado {
    /// Par encontrado. `ledger` é um `Vec` porque na etapa em lote uma linha do banco corresponde
    /// a vários lançamentos nossos; nas outras etapas ele tem exatamente um.
    Conciliado { etapa: Etapa, banco: LinhaDoExtrato, ledger: Vec<LinhaDoLedger> },
    /// Mesma referência, valores diferentes: o caso mais grave, alguém errou o valor.
    DivergenciaDeValor { banco: LinhaDoExtrato, ledger: LinhaDoLedger },
    /// O banco tem, nós não (tarifa, estorno, crédito inesperado).
    SoNoBanco(LinhaDoExtrato),
    /// Nós temos, o banco não (ainda não liquidou, ou falhou sem avisar).
    SoNoLedger(LinhaDoLedger),
    /// O banco tem, mas ainda não contabilizou (`Sts` diferente de `BOOK`, em geral `PDNG`).
    /// Não entra em nenhuma etapa: um pendente pode ser desfeito pelo banco, então casá-lo
    /// diria "pago" para um pagamento que talvez não aconteça. Fica à parte, com o status, para
    /// que quem investiga ligue esta linha ao "só no ledger" do mesmo pagamento, se houver.
    NaoContabilizadoNoBanco(LinhaDoExtrato),
}

// <regiao conciliar>
/// Cruza o extrato com o ledger e devolve um resultado por par ou por linha sem par.
///
/// Recebe os dois `Vec` por valor (sem `&`): a função passa a ser dona das linhas e pode
/// movê-las para dentro dos resultados sem copiar. Quem chamou não usa mais os vetores depois.
/// Cada linha, do banco ou do ledger, termina em exatamente um resultado.
pub fn conciliar(banco: Vec<LinhaDoExtrato>, ledger: Vec<LinhaDoLedger>) -> Vec<Resultado> {
    let mut resultados = Vec::new();
    // O ledger vira um vetor de Option: Some = ainda livre, None = já usado num par. Tirar do
    // meio de um Vec com `remove` deslocaria todos os seguintes e mudaria as posições que o
    // índice abaixo guardou; trocar por None (com `take()`) mantém as posições e custa O(1).
    // `into_iter().map(Some).collect()`: consome o Vec, embrulha cada linha em Some e monta
    // um Vec novo. `Some` é usado como função; o tipo do resultado vem da anotação à esquerda.
    let mut livres_ledger: Vec<Option<LinhaDoLedger>> = ledger.into_iter().map(Some).collect();
    // Linhas do banco que a etapa 1 não casou; seguem para a etapa 2.
    let mut livres_banco: Vec<LinhaDoExtrato> = Vec::new();
    // Antes de tudo, separa o que o banco ainda não efetivou. `partition` divide o Vec em dois
    // pela condição: os contabilizados seguem para as etapas, os outros viram pendência.
    let (banco, nao_contabilizados): (Vec<_>, Vec<_>) = banco.into_iter().partition(LinhaDoExtrato::contabilizado);

    // Etapa 1: exata, pela referência ponta a ponta. Um índice por referência evita comparar
    // cada linha do banco com todas as do ledger (O(n·m) vira O(n+m)): com 500 mil linhas de
    // cada lado, é a diferença entre segundos e horas.
    // Referência -> posições no ledger. É uma lista porque a mesma referência pode aparecer
    // mais de uma vez (um lançamento duplicado por engano), e cada linha do banco consome uma.
    let mut por_referencia: HashMap<String, Vec<usize>> = HashMap::new();
    for (i, l) in livres_ledger.iter().enumerate() {
        if let Some(l) = l {
            // entry + or_default: pega a lista da chave, criando uma vazia se ainda não existe.
            por_referencia.entry(l.referencia.clone()).or_default().push(i);
        }
    }
    for b in banco {
        // and_then encadeia passos que podem dar None: sem EndToEndId, None; referência que
        // não está no índice, None; lista já esgotada, None. Só chega a Some(posição) se
        // tudo existir. `remove(0)` pega a mais antiga, na ordem em que foram lançadas.
        let achou = b.end_to_end_id.as_ref().and_then(|e2e| {
            por_referencia.get_mut(e2e).and_then(|fila| if fila.is_empty() { None } else { Some(fila.remove(0)) })
        });
        match achou {
            Some(i) => {
                // Cada posição entra no índice uma vez e sai dele aqui, então ela ainda está
                // livre: o `expect` documenta essa certeza e pararia o programa se fosse falsa.
                let l = livres_ledger[i].take().expect("posição livre");
                // Referência igual e valor diferente não desce para as outras etapas: a
                // referência prova que é o mesmo pagamento, então a diferença é um erro a
                // investigar, não um sinal de que o par está errado.
                if l.valor_centavos == b.valor_centavos {
                    resultados.push(Resultado::Conciliado { etapa: Etapa::Exata, banco: b, ledger: vec![l] });
                } else {
                    resultados.push(Resultado::DivergenciaDeValor { banco: b, ledger: l });
                }
            }
            None => livres_banco.push(b),
        }
    }

    // Etapa 2: tolerante, mesmo valor e data próxima.
    // Para linhas sem referência em comum, como um depósito de terceiro: o banco registrou no
    // dia 3 e nós no dia 4 (fuso, corte do dia, fim de semana). Um dia de folga cobre esses
    // casos sem abrir demais. Fica com o PRIMEIRO lançamento livre que servir; se houver dois
    // iguais, pode escolher o "errado", mas os dois têm o mesmo valor, então o saldo fecha.
    // Esta busca é linear no ledger para cada linha do banco (O(n·m)), aceitável porque só
    // chega aqui o que a etapa 1 não resolveu.
    let mut sobra_banco = Vec::new();
    for b in livres_banco {
        // `position` percorre o iterador e devolve Some(índice) do primeiro que satisfaz a
        // closure, ou None. `is_some_and` testa o conteúdo de um Option (None dá false).
        let achou = livres_ledger.iter().position(|l| {
            l.as_ref().is_some_and(|l| l.valor_centavos == b.valor_centavos && distancia_em_dias(&l.data, &b.data) <= 1)
        });
        match achou {
            Some(i) => {
                let l = livres_ledger[i].take().expect("posição livre");
                resultados.push(Resultado::Conciliado { etapa: Etapa::Tolerante, banco: b, ledger: vec![l] });
            }
            None => sobra_banco.push(b),
        }
    }

    // Etapa 3: muitos para um. O banco liquidou vários pagamentos numa linha só.
    let mut sem_par = Vec::new();
    for b in sobra_banco {
        // Candidatos: lançamentos livres do mesmo dia, do mesmo sentido (todos saídas ou todos
        // entradas) e menores, em valor absoluto, que a linha do banco. Cada filtro corta a
        // busca exponencial abaixo; sem eles, qualquer combinação do dia seria testada.
        // `filter` mantém só os índices em que a closure dá true; `collect` junta num Vec.
        // `|&i|` desmonta a referência que o filter passa e entrega o usize direto.
        let candidatos: Vec<usize> = (0..livres_ledger.len())
            .filter(|&i| {
                livres_ledger[i].as_ref().is_some_and(|l| {
                    l.data == b.data && l.valor_centavos.signum() == b.valor_centavos.signum() && l.valor_centavos.abs() < b.valor_centavos.abs()
                })
            })
            .collect();
        let valores: Vec<i64> = candidatos.iter().map(|&i| livres_ledger[i].as_ref().map_or(0, |l| l.valor_centavos)).collect();
        // 4 é o tamanho máximo do grupo: com 20 candidatos, grupos de até 4 são cerca de 6 mil
        // combinações; sem limite seriam mais de 1 milhão (2 elevado a 20).
        match soma_exata(&valores, b.valor_centavos, 4) {
            Some(indices) => {
                // `indices` aponta para `candidatos`, que aponta para `livres_ledger`: dois
                // níveis de índice. `filter_map` descarta os None (que não acontecem aqui).
                let grupo = indices.iter().filter_map(|&k| livres_ledger[candidatos[k]].take()).collect();
                resultados.push(Resultado::Conciliado { etapa: Etapa::MuitosParaUm, banco: b, ledger: grupo });
            }
            None => sem_par.push(b),
        }
    }

    // O que sobrou vira pendência. `Resultado::SoNoBanco` usado como função embrulha cada
    // linha; `flatten` num iterador de Option pula os None (os lançamentos já casados).
    resultados.extend(sem_par.into_iter().map(Resultado::SoNoBanco));
    resultados.extend(nao_contabilizados.into_iter().map(Resultado::NaoContabilizadoNoBanco));
    resultados.extend(livres_ledger.into_iter().flatten().map(Resultado::SoNoLedger));
    resultados
}
// </regiao conciliar>

/// Quantos dias separam duas datas "AAAA-MM-DD". Se alguma não puder ser lida, devolve o
/// maior i64 possível: a comparação `<= 1` da etapa tolerante falha e a linha não casa por
/// engano. É a escolha segura, porque errar aqui produziria um par falso.
fn distancia_em_dias(a: &str, b: &str) -> i64 {
    match (dias(a), dias(b)) {
        (Some(x), Some(y)) => (x - y).abs(),
        _ => i64::MAX,
    }
}

/// Procura até `max` valores (índices distintos) cuja soma dá `alvo`. É o problema da soma de
/// subconjuntos, exponencial no pior caso; por isso o limite de tamanho do grupo e os
/// candidatos já filtrados por data e sinal. Com milhares de candidatos, agrupe por lote
/// informado pelo banco em vez de adivinhar.
///
/// Devolve as posições (em `valores`) do primeiro grupo encontrado, em ordem de posição.
/// A busca para no primeiro que servir: se dois grupos diferentes somarem o alvo, fica o que
/// aparece antes, e o relatório pode apontar o grupo errado. É por isso que esta é a última
/// etapa e que, na vida real, o detalhe do lote enviado pelo banco vale mais que a adivinhação.
fn soma_exata(valores: &[i64], alvo: i64, max: usize) -> Option<Vec<usize>> {
    /// Busca com retrocesso (backtracking): escolhe um valor, tenta completar o resto do alvo
    /// com os seguintes e, se não der, desfaz a escolha e tenta o próximo. `alvo` é o quanto
    /// ainda falta; `inicio` impede reusar um valor ou testar a mesma combinação em outra
    /// ordem; `escolhidos` é o caminho atual, emprestado como `&mut` para todas as chamadas.
    fn buscar(v: &[i64], alvo: i64, inicio: usize, max: usize, escolhidos: &mut Vec<usize>) -> bool {
        // Pelo menos 2: um grupo de 1 seria um par simples, que a etapa 2 já teria achado.
        if alvo == 0 && escolhidos.len() >= 2 {
            return true;
        }
        if escolhidos.len() == max {
            return false;
        }
        for i in inicio..v.len() {
            escolhidos.push(i);
            if buscar(v, alvo - v[i], i + 1, max, escolhidos) {
                return true;
            }
            escolhidos.pop();
        }
        false
    }
    let mut escolhidos = Vec::new();
    // `then_some`: true vira Some(escolhidos), false vira None.
    buscar(valores, alvo, 0, max, &mut escolhidos).then_some(escolhidos)
}

#[cfg(test)]
mod testes {
    use super::*;

    // Atalhos para montar linhas de teste com só o que importa (referência, valor, data).
    fn b(e2e: Option<&str>, valor: i64, data: &str) -> LinhaDoExtrato {
        LinhaDoExtrato { ntry_ref: "n".into(), valor_centavos: valor, data: data.into(), end_to_end_id: e2e.map(Into::into), informacao: String::new(), status: "BOOK".into() }
    }

    fn l(r: &str, valor: i64, data: &str) -> LinhaDoLedger {
        LinhaDoLedger { data: data.into(), referencia: r.into(), descricao: String::new(), valor_centavos: valor }
    }

    // Prova que cada etapa resolve o caso dela, e na ordem certa: "A" casa pela referência
    // (exata); o depósito de 500 sem referência casa com DEP um dia depois (tolerante); os
    // -300 do banco são X + Y = -100 + -200 (em lote); os -9 da tarifa sobram só no banco;
    // Z (-70) sobra só no ledger. Repare que X (-100) tem o mesmo valor de A: a etapa
    // tolerante, sozinha, não teria como saber qual dos dois é o pagamento A; a exata sabe.
    #[test]
    fn cada_etapa_pega_o_seu_caso() {
        let r = conciliar(
            vec![b(Some("A"), -100, "2027-01-04"), b(None, 500, "2027-01-03"), b(None, -300, "2027-01-04"), b(None, -9, "2027-01-04")],
            vec![l("A", -100, "2027-01-04"), l("DEP", 500, "2027-01-04"), l("X", -100, "2027-01-04"), l("Y", -200, "2027-01-04"), l("Z", -70, "2027-01-04")],
        );
        let etapas: Vec<_> = r.iter().filter_map(|x| if let Resultado::Conciliado { etapa, .. } = x { Some(etapa.clone()) } else { None }).collect();
        assert_eq!(etapas, vec![Etapa::Exata, Etapa::Tolerante, Etapa::MuitosParaUm]);
        assert!(r.iter().any(|x| matches!(x, Resultado::SoNoBanco(b) if b.valor_centavos == -9)));
        assert!(r.iter().any(|x| matches!(x, Resultado::SoNoLedger(l) if l.referencia == "Z")));
    }

    // Prova que referência igual com valor diferente vira DivergenciaDeValor e não um par
    // conciliado nem duas pendências soltas (só no banco e só no ledger), que esconderiam que
    // se trata do mesmo pagamento. `matches!` testa se um valor casa com um padrão.
    #[test]
    fn mesma_referencia_com_valor_diferente_e_divergencia() {
        let r = conciliar(vec![b(Some("A"), -2550, "2027-01-04")], vec![l("A", -2500, "2027-01-04")]);
        assert!(matches!(r[0], Resultado::DivergenciaDeValor { .. }));
    }
}

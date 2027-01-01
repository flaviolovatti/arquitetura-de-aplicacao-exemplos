//! O algoritmo de conciliação, em etapas da mais confiável para a menos confiável.
//! Cada etapa só olha o que as anteriores deixaram sem par.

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

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Resultado {
    Conciliado { etapa: Etapa, banco: LinhaDoExtrato, ledger: Vec<LinhaDoLedger> },
    /// Mesma referência, valores diferentes: o caso mais grave, alguém errou o valor.
    DivergenciaDeValor { banco: LinhaDoExtrato, ledger: LinhaDoLedger },
    /// O banco tem, nós não (tarifa, estorno, crédito inesperado).
    SoNoBanco(LinhaDoExtrato),
    /// Nós temos, o banco não (ainda não liquidou, ou falhou sem avisar).
    SoNoLedger(LinhaDoLedger),
}

// <regiao conciliar>
pub fn conciliar(banco: Vec<LinhaDoExtrato>, ledger: Vec<LinhaDoLedger>) -> Vec<Resultado> {
    let mut resultados = Vec::new();
    let mut livres_ledger: Vec<Option<LinhaDoLedger>> = ledger.into_iter().map(Some).collect();
    let mut livres_banco: Vec<LinhaDoExtrato> = Vec::new();

    // Etapa 1: exata, pela referência ponta a ponta. Um índice por referência evita comparar
    // cada linha do banco com todas as do ledger (O(n·m) vira O(n+m)): com 500 mil linhas de
    // cada lado, é a diferença entre segundos e horas.
    let mut por_referencia: HashMap<String, Vec<usize>> = HashMap::new();
    for (i, l) in livres_ledger.iter().enumerate() {
        if let Some(l) = l {
            por_referencia.entry(l.referencia.clone()).or_default().push(i);
        }
    }
    for b in banco {
        let achou = b.end_to_end_id.as_ref().and_then(|e2e| {
            por_referencia.get_mut(e2e).and_then(|fila| if fila.is_empty() { None } else { Some(fila.remove(0)) })
        });
        match achou {
            Some(i) => {
                let l = livres_ledger[i].take().expect("posição livre");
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
    let mut sobra_banco = Vec::new();
    for b in livres_banco {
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
        let candidatos: Vec<usize> = (0..livres_ledger.len())
            .filter(|&i| {
                livres_ledger[i].as_ref().is_some_and(|l| {
                    l.data == b.data && l.valor_centavos.signum() == b.valor_centavos.signum() && l.valor_centavos.abs() < b.valor_centavos.abs()
                })
            })
            .collect();
        let valores: Vec<i64> = candidatos.iter().map(|&i| livres_ledger[i].as_ref().map_or(0, |l| l.valor_centavos)).collect();
        match soma_exata(&valores, b.valor_centavos, 4) {
            Some(indices) => {
                let grupo = indices.iter().filter_map(|&k| livres_ledger[candidatos[k]].take()).collect();
                resultados.push(Resultado::Conciliado { etapa: Etapa::MuitosParaUm, banco: b, ledger: grupo });
            }
            None => sem_par.push(b),
        }
    }

    resultados.extend(sem_par.into_iter().map(Resultado::SoNoBanco));
    resultados.extend(livres_ledger.into_iter().flatten().map(Resultado::SoNoLedger));
    resultados
}
// </regiao conciliar>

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
fn soma_exata(valores: &[i64], alvo: i64, max: usize) -> Option<Vec<usize>> {
    fn buscar(v: &[i64], alvo: i64, inicio: usize, max: usize, escolhidos: &mut Vec<usize>) -> bool {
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
    buscar(valores, alvo, 0, max, &mut escolhidos).then_some(escolhidos)
}

#[cfg(test)]
mod testes {
    use super::*;

    fn b(e2e: Option<&str>, valor: i64, data: &str) -> LinhaDoExtrato {
        LinhaDoExtrato { ntry_ref: "n".into(), valor_centavos: valor, data: data.into(), end_to_end_id: e2e.map(Into::into), informacao: String::new() }
    }

    fn l(r: &str, valor: i64, data: &str) -> LinhaDoLedger {
        LinhaDoLedger { data: data.into(), referencia: r.into(), descricao: String::new(), valor_centavos: valor }
    }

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

    #[test]
    fn mesma_referencia_com_valor_diferente_e_divergencia() {
        let r = conciliar(vec![b(Some("A"), -2550, "2027-01-04")], vec![l("A", -2500, "2027-01-04")]);
        assert!(matches!(r[0], Resultado::DivergenciaDeValor { .. }));
    }
}

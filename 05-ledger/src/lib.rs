//! Ledger de dupla entrada com event sourcing.
//!
//! Três ideias, uma por módulo:
//! - [`lancamento`]: um lançamento desbalanceado não consegue chegar ao ledger. O tipo
//!   `LancamentoBalanceado` só nasce passando pela validação; não existe outro construtor.
//! - [`eventos`] e [`armazem`]: o ledger não guarda saldos, guarda fatos (eventos) num log
//!   só de acréscimo. Saldos são consequência e podem ser recalculados a qualquer momento.
//! - [`ledger`]: o agregado que recebe comandos, confere as regras e emite eventos, com
//!   idempotência pela chave e controle de concorrência otimista pela versão.
//!
//! E um módulo de apoio, [`dinheiro`], com o newtype `Centavos` usado por todos.
//!
//! Papel deste arquivo: é a raiz da biblioteca (o crate `ledger`). Só declara os módulos;
//! `main.rs` (a demo) e `tests/propriedades.rs` usam a biblioteca de fora, como qualquer
//! outro programa usaria, pelos caminhos `ledger::lancamento`, `ledger::ledger` etc.

// `pub mod x;` diz ao compilador que existe o arquivo `src/x.rs` e que ele é visível para
// quem usa a biblioteca. Sem `pub`, o módulo seria interno ao crate.
pub mod armazem;
pub mod dinheiro;
pub mod eventos;
pub mod lancamento;
pub mod ledger;

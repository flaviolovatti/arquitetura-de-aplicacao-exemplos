//! Ledger de dupla entrada com event sourcing.
//!
//! Três ideias, uma por módulo:
//! - [`lancamento`]: um lançamento desbalanceado não consegue chegar ao ledger. O tipo
//!   `LancamentoBalanceado` só nasce passando pela validação; não existe outro construtor.
//! - [`eventos`] e [`armazem`]: o ledger não guarda saldos, guarda fatos (eventos) num log
//!   só de acréscimo. Saldos são consequência e podem ser recalculados a qualquer momento.
//! - [`ledger`]: o agregado que recebe comandos, confere as regras e emite eventos, com
//!   idempotência pela chave e controle de concorrência otimista pela versão.

pub mod armazem;
pub mod dinheiro;
pub mod eventos;
pub mod lancamento;
pub mod ledger;

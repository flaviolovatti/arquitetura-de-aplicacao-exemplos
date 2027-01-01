//! O armazém de eventos (event store): um log só de acréscimo, com controle de concorrência
//! otimista pela versão.

use crate::eventos::Evento;
use std::fs::{File, OpenOptions};
use std::io::{self, BufRead, BufReader, Write};
use std::path::PathBuf;

/// Outro processo gravou antes: a versão esperada não é mais a atual.
#[derive(Debug, PartialEq, Eq)]
pub struct ConflitoDeVersao {
    pub esperada: u64,
    pub atual: u64,
}

impl std::fmt::Display for ConflitoDeVersao {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "conflito de versão: esperava {}, atual {}", self.esperada, self.atual)
    }
}

impl std::error::Error for ConflitoDeVersao {}

// <regiao armazem>
/// O contrato de qualquer armazém de eventos. `anexar` só grava se a versão atual for a
/// esperada: dois comandos concorrentes que leram a mesma versão não conseguem gravar os dois.
/// O perdedor recebe `ConflitoDeVersao`, relê o estado e tenta de novo (ou desiste).
pub trait ArmazemDeEventos {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ConflitoDeVersao>;
    fn ler_tudo(&self) -> Vec<Evento>;
    fn versao(&self) -> u64;
}
// </regiao armazem>

#[derive(Default)]
pub struct EmMemoria {
    eventos: Vec<Evento>,
}

impl ArmazemDeEventos for EmMemoria {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ConflitoDeVersao> {
        let atual = self.versao();
        if atual != versao_esperada {
            return Err(ConflitoDeVersao { esperada: versao_esperada, atual });
        }
        self.eventos.extend_from_slice(eventos);
        Ok(self.versao())
    }

    fn ler_tudo(&self) -> Vec<Evento> {
        self.eventos.clone()
    }

    fn versao(&self) -> u64 {
        self.eventos.len() as u64
    }
}

/// Armazém em arquivo: uma linha por evento, sempre no fim do arquivo (append), com `fsync`
/// depois de cada gravação. Nunca reescreve uma linha. Se o processo cair no meio de uma
/// linha, a linha incompleta é ignorada na leitura.
///
/// Em produção, o mesmo papel é de uma tabela `eventos (stream, versao, dados)` com chave
/// única em `(stream, versao)` no Postgres, ou de um produto como o EventStoreDB.
pub struct Arquivo {
    caminho: PathBuf,
    cache: Vec<Evento>,
}

impl Arquivo {
    pub fn abrir(caminho: impl Into<PathBuf>) -> io::Result<Self> {
        let caminho = caminho.into();
        let mut cache = Vec::new();
        if caminho.exists() {
            for linha in BufReader::new(File::open(&caminho)?).lines() {
                let linha = linha?;
                if let Ok(e) = Evento::de_linha(&linha) {
                    cache.push(e);
                }
            }
        }
        Ok(Arquivo { caminho, cache })
    }
}

impl ArmazemDeEventos for Arquivo {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ConflitoDeVersao> {
        let atual = self.versao();
        if atual != versao_esperada {
            return Err(ConflitoDeVersao { esperada: versao_esperada, atual });
        }
        let mut texto = String::new();
        for e in eventos {
            texto.push_str(&e.para_linha());
            texto.push('\n');
        }
        // Um único write para o lote: ou o lançamento inteiro entra, ou a linha fica truncada e é ignorada.
        let gravou = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.caminho)
            .and_then(|mut f| f.write_all(texto.as_bytes()).and_then(|_| f.sync_data()));
        if let Err(erro) = gravou {
            // Falha de disco não é conflito, mas para o exemplo tratamos como "não gravou".
            eprintln!("falha ao gravar eventos: {erro}");
            return Err(ConflitoDeVersao { esperada: versao_esperada, atual });
        }
        self.cache.extend_from_slice(eventos);
        Ok(self.versao())
    }

    fn ler_tudo(&self) -> Vec<Evento> {
        self.cache.clone()
    }

    fn versao(&self) -> u64 {
        self.cache.len() as u64
    }
}

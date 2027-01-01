//! O armazém de eventos (event store): um log só de acréscimo, com controle de concorrência
//! otimista pela versão.
//!
//! Papel no exemplo: guarda os `Evento`s (`eventos.rs`) e os devolve para o replay. O
//! `Ledger` (`ledger.rs`) é genérico sobre a trait `ArmazemDeEventos`, então funciona igual
//! com as duas implementações daqui: `EmMemoria` (testes e o cenário de concorrência da demo)
//! e `Arquivo` (o resto da demo, que depois relê o arquivo para provar o replay).
//!
//! "Versão" é simplesmente quantos eventos o log tem. Quem leu o log com 3 eventos e quer
//! gravar diz "espero a versão 3"; se outro gravou antes, a versão agora é 4 e a gravação
//! é recusada. Ninguém trava nada enquanto lê: por isso o controle é "otimista".

use crate::eventos::Evento;
use std::fs::{File, OpenOptions};
use std::io::{self, BufRead, BufReader, Write};
use std::path::PathBuf;

/// Outro processo gravou antes: a versão esperada não é mais a atual.
#[derive(Debug, PartialEq, Eq)]
pub struct ConflitoDeVersao {
    /// A versão que quem tentou gravar tinha lido.
    pub esperada: u64,
    /// A versão que o log tinha no momento da gravação (maior, porque alguém gravou antes).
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
// `trait`: um contrato de métodos, como uma interface. Qualquer tipo que implemente os três
// métodos pode ser usado como armazém pelo `Ledger`.
// `&mut self` em `anexar`: gravar exige empréstimo exclusivo (de escrita); `&self` nos
// outros dois: ler só precisa de empréstimo compartilhado. O compilador garante que ninguém
// lê o armazém enquanto outro trecho o modifica.
pub trait ArmazemDeEventos {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ConflitoDeVersao>;
    fn ler_tudo(&self) -> Vec<Evento>;
    fn versao(&self) -> u64;
}
// </regiao armazem>

/// Armazém em memória: um `Vec` de eventos. Some quando o programa termina; serve para
/// testes e para mostrar a concorrência sem mexer em disco.
#[derive(Default)]
pub struct EmMemoria {
    eventos: Vec<Evento>,
}

// `impl Trait for Tipo`: é aqui que `EmMemoria` cumpre o contrato `ArmazemDeEventos`.
impl ArmazemDeEventos for EmMemoria {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ConflitoDeVersao> {
        // A conferência e a gravação acontecem juntas porque `&mut self` garante que só um
        // trecho de código mexe no Vec por vez; não há como alguém gravar no meio.
        let atual = self.versao();
        if atual != versao_esperada {
            return Err(ConflitoDeVersao { esperada: versao_esperada, atual });
        }
        // `extend_from_slice` copia (clona) os eventos para dentro: o chamador continua dono
        // dos dele e ainda os usa para atualizar o estado.
        self.eventos.extend_from_slice(eventos);
        Ok(self.versao())
    }

    fn ler_tudo(&self) -> Vec<Evento> {
        // Devolve uma cópia: quem lê não consegue alterar o log por baixo do armazém.
        self.eventos.clone()
    }

    fn versao(&self) -> u64 {
        // `as u64`: conversão explícita de tipo numérico (Rust não converte sozinho).
        self.eventos.len() as u64
    }
}

/// Armazém em arquivo: uma linha por evento, sempre no fim do arquivo (append), com `fsync`
/// depois de cada gravação. Nunca reescreve uma linha. Se o processo cair no meio de uma
/// linha, a linha incompleta é ignorada na leitura.
///
/// Em produção, o mesmo papel é de uma tabela `eventos (stream, versao, dados)` com chave
/// única em `(stream, versao)` no Postgres, ou de um produto como o EventStoreDB.
///
/// Limite deste exemplo: a versão é conferida contra o `cache` deste objeto, não contra o
/// arquivo. Dois processos abrindo o mesmo arquivo não enxergam as gravações um do outro; a
/// proteção contra concorrência vale dentro de um processo. No Postgres, a chave única em
/// `(stream, versao)` é que faria o segundo `INSERT` falhar.
pub struct Arquivo {
    caminho: PathBuf,
    /// Cópia em memória de tudo o que está no arquivo, para não reler o disco a cada comando.
    cache: Vec<Evento>,
}

impl Arquivo {
    /// Abre (ou prepara para criar) o arquivo de eventos e carrega o que já houver nele.
    ///
    /// `io::Result<Self>` é um `Result` cujo erro é de entrada e saída: disco cheio, sem
    /// permissão, arquivo ilegível.
    // `impl Into<PathBuf>`: aceita qualquer tipo que saiba virar um caminho (`&str`,
    // `String`, `&PathBuf`...), sem precisar escrever uma função para cada um.
    pub fn abrir(caminho: impl Into<PathBuf>) -> io::Result<Self> {
        let caminho = caminho.into();
        let mut cache = Vec::new();
        if caminho.exists() {
            // `?` depois de `File::open` e de cada linha: um erro de leitura do disco sobe
            // para quem chamou, em vez de virar um ledger parcial silencioso.
            for linha in BufReader::new(File::open(&caminho)?).lines() {
                let linha = linha?;
                // `if let Ok(e) = ...`: só entra se a linha for um evento válido. Uma linha
                // truncada por queda no meio da gravação não casa e é pulada.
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
        // `append(true)`: o sistema operacional sempre escreve no fim do arquivo; nenhuma
        // linha antiga é sobrescrita. `sync_data` (fsync) só volta quando os bytes estão no
        // disco: sem ele, uma queda de energia logo depois do "ok" poderia perder o evento
        // que o ledger já considerou gravado.
        // `and_then` encadeia passos que podem falhar: o próximo só roda se o anterior deu Ok.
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
        // O cache só é atualizado depois do fsync. Se fosse antes e o disco falhasse, a
        // memória teria um evento que o arquivo não tem, e o replay daria outro saldo.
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

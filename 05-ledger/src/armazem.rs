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
use std::fs::OpenOptions;
use std::io::{self, Write};
use std::path::{Path, PathBuf};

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

/// Por que `anexar` não gravou. São dois casos que pedem reações opostas a quem chama.
#[derive(Debug, PartialEq, Eq)]
pub enum ErroDoArmazem {
    /// Outro comando gravou antes: reler o estado e decidir de novo resolve.
    Conflito(ConflitoDeVersao),
    /// O disco recusou (cheio, sem permissão, pasta inexistente). Reler e repetir não
    /// adianta: é um problema de operação, que deve subir como falha. Guarda a mensagem do
    /// `io::Error` como texto porque `io::Error` não sabe se comparar (`PartialEq`), e os
    /// erros daqui são comparados nos testes.
    Disco(String),
}

impl std::fmt::Display for ErroDoArmazem {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Conflito(c) => write!(f, "{c}"),
            Self::Disco(m) => write!(f, "falha ao gravar eventos: {m}"),
        }
    }
}

impl std::error::Error for ErroDoArmazem {}

// <regiao armazem>
/// O contrato de qualquer armazém de eventos. `anexar` só grava se a versão atual for a
/// esperada: dois comandos concorrentes que leram a mesma versão não conseguem gravar os dois.
/// O perdedor recebe `ErroDoArmazem::Conflito`, relê o estado e tenta de novo (ou desiste).
/// Uma falha de disco volta como `ErroDoArmazem::Disco`, para ninguém repetir à toa.
// `trait`: um contrato de métodos, como uma interface. Qualquer tipo que implemente os três
// métodos pode ser usado como armazém pelo `Ledger`.
// `&mut self` em `anexar`: gravar exige empréstimo exclusivo (de escrita); `&self` nos
// outros dois: ler só precisa de empréstimo compartilhado. O compilador garante que ninguém
// lê o armazém enquanto outro trecho o modifica.
pub trait ArmazemDeEventos {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ErroDoArmazem>;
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
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ErroDoArmazem> {
        // A conferência e a gravação acontecem juntas porque `&mut self` garante que só um
        // trecho de código mexe no Vec por vez; não há como alguém gravar no meio.
        let atual = self.versao();
        if atual != versao_esperada {
            return Err(ErroDoArmazem::Conflito(ConflitoDeVersao { esperada: versao_esperada, atual }));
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
/// linha, `abrir` repara o fim do arquivo antes de aceitar gravações (ver `reparar_cauda`).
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
            // Lê os bytes crus, e não texto: o corte de uma queda pode cair no meio de uma
            // letra acentuada (dois bytes em UTF-8), e ler como texto falharia o arquivo todo.
            // O `?` faz um erro de leitura do disco subir para quem chamou, em vez de virar
            // um ledger parcial silencioso.
            let bytes = std::fs::read(&caminho)?;
            // Toda gravação termina em `\n`. O que vem depois do último `\n` é a cauda de
            // uma gravação que a queda interrompeu (ou nada, no caso normal).
            let fim_das_linhas = bytes.iter().rposition(|&b| b == b'\n').map_or(0, |i| i + 1);
            let (linhas, cauda) = bytes.split_at(fim_das_linhas);
            for linha in linhas.split(|&b| b == b'\n').filter(|l| !l.is_empty()) {
                let linha = std::str::from_utf8(linha).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
                // `if let Ok(e) = ...`: só entra se a linha for um evento válido.
                if let Ok(e) = Evento::de_linha(linha) {
                    cache.push(e);
                }
            }
            if !cauda.is_empty() {
                Self::reparar_cauda(&caminho, cauda, fim_das_linhas as u64, &mut cache)?;
            }
        }
        Ok(Arquivo { caminho, cache })
    }

    // <regiao cauda>
    /// Trata a última linha, a que ficou sem `\n` por causa de uma queda no meio da gravação.
    ///
    /// Deixá-la como está não basta: a próxima gravação seria colada nela, numa linha só, e
    /// o evento novo (já confirmado a quem chamou) sumiria no replay seguinte. Então:
    /// - se a cauda é um evento inteiro (a queda cortou só o `\n`), ele é aceito e o `\n`
    ///   é completado. Aceitar é seguro: quem gravou não recebeu confirmação e, se repetir
    ///   o comando com a mesma chave, a idempotência responde "já registrado";
    /// - senão, a cauda é lixo de uma gravação que nunca foi confirmada: o arquivo é
    ///   truncado no fim da última linha completa, com um aviso do que foi descartado.
    fn reparar_cauda(caminho: &Path, cauda: &[u8], fim_das_linhas: u64, cache: &mut Vec<Evento>) -> io::Result<()> {
        let f = OpenOptions::new().append(true).open(caminho)?;
        match std::str::from_utf8(cauda).ok().and_then(|t| Evento::de_linha(t).ok()) {
            Some(e) => {
                cache.push(e);
                (&f).write_all(b"\n")?;
            }
            None => {
                eprintln!(
                    "aviso: {} termina com uma gravação incompleta ({} bytes); descartada",
                    caminho.display(),
                    cauda.len()
                );
                // `set_len` corta o arquivo neste tamanho: a próxima gravação começa logo
                // depois do último `\n`, numa linha nova.
                f.set_len(fim_das_linhas)?;
            }
        }
        // O reparo também passa pelo fsync: se cair de novo agora, o disco fica como antes
        // ou já reparado, nunca com a próxima gravação colada no lixo.
        f.sync_data()
    }
    // </regiao cauda>
}

impl ArmazemDeEventos for Arquivo {
    fn anexar(&mut self, versao_esperada: u64, eventos: &[Evento]) -> Result<u64, ErroDoArmazem> {
        let atual = self.versao();
        if atual != versao_esperada {
            return Err(ErroDoArmazem::Conflito(ConflitoDeVersao { esperada: versao_esperada, atual }));
        }
        let mut texto = String::new();
        for e in eventos {
            texto.push_str(&e.para_linha());
            texto.push('\n');
        }
        // Um único write para o lote: ou o lançamento inteiro entra, ou a linha fica truncada e é descartada na próxima abertura.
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
        // `map_err` troca o tipo do erro: o `io::Error` vira `ErroDoArmazem::Disco`, e o `?`
        // o devolve antes de tocar no cache.
        gravou.map_err(|erro| ErroDoArmazem::Disco(erro.to_string()))?;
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

#[cfg(test)]
mod testes {
    use super::*;
    use crate::eventos::Natureza;

    /// Os testes devolvem `Result` para usar `?` em vez de `unwrap` (o lint do workspace
    /// avisa de `unwrap`); um `Err` faz o teste falhar mostrando o erro.
    type Resultado = Result<(), Box<dyn std::error::Error>>;

    /// Um arquivo só deste teste na pasta temporária (o id do processo evita colisão entre
    /// execuções paralelas do `cargo test`).
    fn arquivo_de_teste(nome: &str) -> PathBuf {
        let caminho = std::env::temp_dir().join(format!("ledger-teste-{}-{nome}.eventos", std::process::id()));
        let _ = std::fs::remove_file(&caminho);
        caminho
    }

    fn abertura(conta: &str) -> Evento {
        Evento::ContaAberta { conta: conta.into(), natureza: Natureza::Ativo, pode_ficar_negativa: false }
    }

    /// Simula uma queda no meio da gravação: a última linha ficou cortada e sem `\n`. O evento
    /// gravado depois da reabertura tem de sobreviver ao replay seguinte.
    #[test]
    fn linha_cortada_no_fim_nao_engole_a_proxima_gravacao() -> Resultado {
        let caminho = arquivo_de_teste("cortada");
        let cortada = abertura("bancos:cortado").para_linha();
        let inteira = abertura("bancos:aurora").para_linha();
        std::fs::write(&caminho, format!("{inteira}\n{}", &cortada[..cortada.len() - 8]))?;

        let mut arquivo = Arquivo::abrir(&caminho)?;
        assert_eq!(arquivo.versao(), 1);
        arquivo.anexar(1, &[abertura("clientes:ana")])?;

        let relido = Arquivo::abrir(&caminho)?;
        assert_eq!(relido.ler_tudo(), vec![abertura("bancos:aurora"), abertura("clientes:ana")]);
        let _ = std::fs::remove_file(&caminho);
        Ok(())
    }

    /// A queda cortou só o `\n`: o evento está inteiro e é aceito, e a próxima gravação
    /// começa numa linha nova.
    #[test]
    fn ultima_linha_valida_sem_quebra_e_mantida() -> Resultado {
        let caminho = arquivo_de_teste("sem-quebra");
        std::fs::write(&caminho, abertura("bancos:aurora").para_linha())?;

        let mut arquivo = Arquivo::abrir(&caminho)?;
        assert_eq!(arquivo.versao(), 1);
        arquivo.anexar(1, &[abertura("clientes:ana")])?;

        let relido = Arquivo::abrir(&caminho)?;
        assert_eq!(relido.ler_tudo(), vec![abertura("bancos:aurora"), abertura("clientes:ana")]);
        let _ = std::fs::remove_file(&caminho);
        Ok(())
    }

    /// O corte pode cair no meio de uma letra acentuada (dois bytes em UTF-8). Abrir não pode
    /// falhar por causa da cauda ilegível.
    #[test]
    fn corte_no_meio_de_um_acento_nao_impede_de_abrir() -> Resultado {
        let caminho = arquivo_de_teste("acento");
        let mut bytes = format!("{}\n", abertura("bancos:aurora").para_linha()).into_bytes();
        bytes.extend_from_slice(&"ContaAberta\tconta:ação".as_bytes()[..20]);
        std::fs::write(&caminho, bytes)?;

        let arquivo = Arquivo::abrir(&caminho)?;
        assert_eq!(arquivo.ler_tudo(), vec![abertura("bancos:aurora")]);
        let _ = std::fs::remove_file(&caminho);
        Ok(())
    }

    /// Uma falha de disco não pode se passar por conflito: quem recebe conflito relê e
    /// repete, o que contra um disco quebrado só repetiria a falha.
    #[test]
    fn falha_de_disco_nao_vira_conflito() -> Resultado {
        // Uma pasta que não existe: `abrir` aceita (o arquivo seria criado na primeira
        // gravação), mas `anexar` não consegue criar o arquivo.
        let caminho = std::env::temp_dir().join(format!("ledger-teste-{}-sem-pasta", std::process::id())).join("x.eventos");
        let mut arquivo = Arquivo::abrir(&caminho)?;
        let resultado = arquivo.anexar(0, &[abertura("bancos:aurora")]);
        assert!(matches!(resultado, Err(ErroDoArmazem::Disco(_))), "veio {resultado:?}");
        assert_eq!(arquivo.versao(), 0);
        Ok(())
    }
}

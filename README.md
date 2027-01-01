# Exemplos de arquitetura de aplicação: pagamentos conta a conta

Sete aplicações pequenas, mas completas, que juntas formam o caminho de um pagamento: ler o saldo no banco, decidir o risco, criar o pagamento, movimentar o dinheiro, registrar no razão, receber o aviso do banco e conferir o extrato no fim do dia. Os bancos são fictícios e rodam num simulador que falha de propósito.

Continua o [caderno de arquitetura de aplicação](https://flaviolovatti.github.io/arquitetura-de-aplicacao/), um dos cadernos da [Trilha dos cadernos](https://flaviolovatti.github.io/). Lá cada técnica aparece isolada. Aqui elas aparecem juntas e sob falha real. O código é comentado em português e cada exemplo tem:

- o **código antes**: o problema acontecendo;
- o **código depois**: a técnica aplicada, com o porquê de cada decisão nos comentários;
- uma **demo** que roda os cenários lado a lado, sem rede nem Docker;
- **testes**;
- uma **página em `docs/`** com caso de uso, diagramas (Mermaid), simulador interativo quando faz sentido, limites, ferramentas de mercado, exercícios para evoluir e perguntas de entrevista.

Abra `docs/index.html` no navegador para começar. Se publicar com o GitHub Pages (pasta `docs/`), as páginas ficam online.

## Os exemplos

| # | Exemplo | Linguagem | Técnicas | Página |
|---|---|---|---|---|
| — | Visão geral | — | C4, sequência completa, garantias por salto | [docs/ponta-a-ponta.html](docs/ponta-a-ponta.html) |
| 00 | Bancos simulados | Go | três APIs diferentes, caos configurável, webhooks assinados, camt.053 | [docs/00-bancos-simulados.html](docs/00-bancos-simulados.html) |
| 01 | Conector bancário | Go | camada anticorrupção, timeout, retry com jitter, circuit breaker, bulkhead, rate limit, falha ambígua, W3C traceparent | [docs/01-conector-bancario.html](docs/01-conector-bancario.html) |
| 02 | Risk Engine | Java | ingestão de saldos, frescor com orçamento de latência, reserva atômica, regras como dados, tipos selados, modo sombra, auditoria, virtual threads | [docs/02-risk-engine.html](docs/02-risk-engine.html) |
| 03 | API de pagamentos | Java + Spring Boot | Idempotency-Key, transactional outbox, relay, Problem Details, lock otimista, Spring Modulith | [docs/03-api-de-pagamentos.html](docs/03-api-de-pagamentos.html) |
| 04 | Saga de transferência | Java + Temporal | passos compensáveis, pivô e repetíveis; orquestrador à mão e workflow durável | [docs/04-saga-de-transferencia.html](docs/04-saga-de-transferencia.html) |
| 05 | Ledger | Rust | dupla entrada, event sourcing, "parse, don't validate", versão otimista, testes de propriedade | [docs/05-ledger.html](docs/05-ledger.html) |
| 06 | Receptor de webhooks | Go | HMAC com anti-replay e rotação, inbox, ordem por versão, backpressure, DLQ | [docs/06-receptor-de-webhooks.html](docs/06-receptor-de-webhooks.html) |
| 07 | Reconciliação | Rust | ISO 20022 camt.053 em streaming, conciliação exata, tolerante e em lote | [docs/07-reconciliacao.html](docs/07-reconciliacao.html) |

Ordem de estudo recomendada: a da tabela. A página [ponta a ponta](docs/ponta-a-ponta.html) mostra como tudo se liga.

## Requisitos

- **Go 1.25+**
- **JDK 25** (o `maven-enforcer-plugin` recusa versões menores; `.sdkmanrc` e `.java-version` já apontam para a 25). Não precisa instalar o Maven: o `./mvnw` baixa a versão certa.
- **Rust 1.85+** (edição 2024)
- Python 3.10+ (só para conferir as páginas)
- Docker, apenas para os módulos com framework rodando contra infraestrutura de verdade

## Rodando

```bash
make demos      # todas as demos, sem rede nem Docker
make testes     # Go (com -race), Java, Rust (com clippy) e conferência das páginas
```

Ou um exemplo por vez:

```bash
go run ./01-conector-bancario/cmd/demo
./mvnw -q -pl 02-risk-engine compile exec:java
./mvnw -q -pl 03-api-de-pagamentos/nucleo compile exec:java
./mvnw -q -pl 04-saga-de-transferencia/nucleo compile exec:java
cargo run -p ledger
go run ./06-receptor-de-webhooks/cmd/demo
cargo run -p reconciliacao
```

### Módulos com framework

A API de pagamentos e a saga têm, cada uma, um **núcleo** sem dependências (toda a regra, a demo e os testes) e um **módulo de framework** só com adaptadores:

- `03-api-de-pagamentos/app-spring`: Spring Boot 4, `JdbcClient`, `RestClient`, Kafka, Spring Modulith;
- `04-saga-de-transferencia/app-temporal`: o mesmo fluxo da saga como workflow do Temporal, com testes num servidor em memória.

Ficam no perfil Maven `frameworks`, para que os núcleos continuem compilando mesmo se uma versão de framework mudar de API:

```bash
./mvnw -Pframeworks verify
docker compose up -d     # Postgres, Redpanda (+ console), Temporal (+ UI), Grafana/OpenTelemetry
```

> **Sobre a verificação.** Os núcleos em Go, Java e Rust, as demos, os testes e as páginas foram compilados, executados e conferidos antes da entrega (os núcleos Java com `--release 21`, um subconjunto do 25). Os dois módulos de framework e o `docker-compose.yml` foram escritos num ambiente sem acesso ao Maven Central nem ao Docker e **não foram compilados nem executados** lá. O job `java-frameworks` do CI compila esses módulos. Se alguma API tiver mudado nas versões fixadas no `pom.xml` raiz (`spring-boot.version`, `spring-modulith.version`, `temporal.version`), o erro aparece nesse job.

## Portas

| Serviço | Porta |
|---|---|
| Bancos simulados | 8081 |
| Conector bancário | 8082 |
| Risk Engine | 8083 |
| API de pagamentos | 8084 |
| Receptor de webhooks | 8086 |
| Postgres · Redpanda · Redpanda Console | 5432 · 19092 · 8090 |
| Temporal · UI | 7233 · 8233 |
| Grafana | 3000 |

## Estrutura

```
00-bancos-simulados/         Go     simulador (pacote simulador + cmd/bancos)
01-conector-bancario/        Go     conector, adaptadores, resiliencia, api, cmd/{conector,demo}
02-risk-engine/              Java   dominio, aplicacao, adaptadores, RiskEngineApp, RiskEngineDemo
03-api-de-pagamentos/
  nucleo/                    Java   regra, idempotência, outbox, demo
  app-spring/                Java   Spring Boot (perfil frameworks)
04-saga-de-transferencia/
  nucleo/                    Java   orquestrador à mão, demo
  app-temporal/              Java   workflow Temporal (perfil frameworks)
05-ledger/                   Rust   biblioteca + demo + testes de propriedade
06-receptor-de-webhooks/     Go     receptor, cmd/{receptor,demo}
07-reconciliacao/            Rust   biblioteca + CLI + dados de exemplo
docs/                        páginas HTML, saídas das demos
scripts/docs.py              confere (ou atualiza) os trechos de código e saídas mostrados nas páginas
scripts/capturar_saidas.sh   roda as demos e grava docs/saidas/
```

Um único `go.mod` na raiz para os três módulos Go, um workspace Cargo na raiz para os dois crates Rust e um POM agregador na raiz para os módulos Java.

## Conferindo as páginas

As páginas mostram trechos marcados no código com `// <regiao nome>` ... `// </regiao nome>` e as saídas das demos. Se o código mudar:

```bash
scripts/capturar_saidas.sh          # roda as demos de novo
python3 scripts/docs.py --atualizar # copia trechos e saídas para as páginas
python3 scripts/docs.py             # confere (é o que o CI roda)
```

## Aviso

Bancos, contas, pessoas e regras de risco são fictícios e servem para estudo. Os formatos de mercado (ISO 20022 camt.053, RFC 9457, W3C Trace Context, Idempotency-Key) seguem as especificações públicas, em subconjunto.

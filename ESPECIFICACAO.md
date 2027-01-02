# Especificação: arquitetura-de-aplicacao-exemplos

Este documento descreve o que foi construído neste repositório: o objetivo, as decisões gerais, os contratos entre os serviços e, para cada exemplo, o caso de uso, as técnicas aplicadas, a estrutura do código, os cenários da demo, os testes, os limites e os exercícios para continuar.

- **Repositório de destino:** `github.com/flaviolovatti/arquitetura-de-aplicacao-exemplos`
- **Continua:** `github.com/flaviolovatti/arquitetura-de-aplicacao` (o caderno de padrões isolados)
- **Data da entrega:** 2027-01-01

---

## 1. Objetivo

O caderno `arquitetura-de-aplicacao` ensina cada padrão isolado, em Java puro, com micro-cenários. Este repositório dá o passo seguinte: **aplicações pequenas, mas completas**, em que os padrões aparecem juntos, sob falha real, num domínio próximo do dia a dia de conectividade bancária.

O fio condutor é um único cenário: **uma plataforma de pagamentos conta a conta que conversa com três bancos fictícios**. Os sete exemplos formam o caminho de um pagamento, do saldo lido no banco até a reconciliação do extrato no fim do dia.

Cada exemplo entrega:

| Item | Descrição |
|---|---|
| Código "antes" | a versão ingênua, que funciona no caminho feliz e quebra sob falha |
| Código "depois" | a técnica aplicada, com o porquê de cada decisão em comentários em português do Brasil |
| Demo | roda os cenários lado a lado, no mesmo processo, sem rede nem Docker |
| Testes | unitários, de contrato contra o simulador e, onde cabe, de propriedade |
| Página HTML | caso de uso, diagramas Mermaid, trechos de código, simulador interativo (quando faz sentido), saída da demo, limites, ferramentas de mercado, exercícios e perguntas de entrevista |

---

## 2. Decisões gerais

### 2.1 Linguagem por problema

| Linguagem | Onde | Por quê |
|---|---|---|
| Go | 00 simulador, 01 conector, 06 webhooks | serviços de rede e integração: muito I/O, concorrência com goroutines e `context`, binário pequeno |
| Java 25 | 02 Risk Engine, 03 API de pagamentos, 04 saga | regra de negócio explícita com records, tipos selados, pattern matching e virtual threads; ecossistema de mercado (Spring, Temporal) |
| Rust 2024 | 05 ledger, 07 reconciliação | onde errar custa dinheiro: invariantes no sistema de tipos, desempenho para arquivos grandes |

### 2.2 Núcleo sem dependências, framework na borda

Todo exemplo tem um **núcleo que usa só a biblioteca padrão** da linguagem: domínio, casos de uso, resiliência, demo e testes. Dois exemplos têm, além disso, um **módulo de framework** só com adaptadores:

- `03-api-de-pagamentos/app-spring`: Spring Boot 4, `JdbcClient`, `RestClient`, Kafka, Spring Modulith;
- `04-saga-de-transferencia/app-temporal`: a mesma saga como workflow do Temporal.

Isso segue o Ports & Adapters do caderno. Na prática, também significa que os núcleos compilam e rodam em qualquer máquina, e que os módulos de framework ficam isolados no perfil Maven `frameworks`: se uma versão de framework mudar de API, os núcleos continuam verdes.

Nos exemplos Rust, os crates de mercado (serde, sqlx, axum, proptest, quick-xml) não entram como dependência: cada módulo diz, em comentário e na página, qual crate usaria em produção, e o exercício correspondente faz a troca.

### 2.3 Convenções

- Dinheiro é sempre **inteiro em centavos** (`int64`, `long`, `i64` com newtype `Centavos`). Conversão para texto só na borda.
- A referência ponta a ponta de um pagamento é o **EndToEndId** (`referencia`), gerado por quem pede e repassado ao banco, ao webhook, ao ledger e ao extrato.
- Erros HTTP seguem **Problem Details (RFC 9457)**, com `type` estável.
- Rastreamento segue **W3C Trace Context** (`traceparent`), escrito à mão no conector para mostrar o mecanismo.
- Trechos de código citados nas páginas são marcados no fonte com `// <regiao nome>` ... `// </regiao nome>` e conferidos por `scripts/docs.py`.
- Toda entrega entre serviços é **pelo menos uma vez**; todo consumidor é idempotente.

### 2.4 Ordem de estudo

00 → 01 → 02 → 03 → 04 → 05 → 06 → 07, que é também a ordem do fluxo de um pagamento. A página `docs/ponta-a-ponta.html` mostra como tudo se liga.

---

## 3. Arquitetura geral

```
App ──POST /v1/pagamentos──▶ 03 API de pagamentos ──decisão──▶ 02 Risk Engine ◀──SaldoLido── 01 Conector
                                   │ outbox                          ▲ leitura fresca ───────────┘  │
                                   ▼                                                                ▼
                             04 Saga ──debitar/creditar──▶ 01 Conector ──────────────────▶ 00 Bancos simulados
                                   │ lançar                                                   │        │
                                   ▼                                                  webhook │        │ camt.053
                              05 Ledger ──lançamentos do dia──▶ 07 Reconciliação ◀────────────┼────────┘
                                                                                              ▼
                                                              06 Receptor de webhooks ──status──▶ 03
```

### 3.1 Portas

| Serviço | Porta |
|---|---|
| Bancos simulados | 8081 |
| Conector bancário | 8082 |
| Risk Engine | 8083 |
| API de pagamentos (Spring) | 8084 |
| Receptor de webhooks | 8086 |
| Postgres · Redpanda · Redpanda Console | 5432 · 19092 · 8090 |
| Temporal · UI | 7233 · 8233 |
| Grafana (otel-lgtm) | 3000 |

### 3.2 Garantias por salto

| Salto | Risco | Garantia | Exemplo |
|---|---|---|---|
| Conector → banco | lentidão, queda, 429, resposta perdida | timeout por tentativa, retry só do seguro, disjuntor, anteparo, limitador, consulta antes de repetir | 01 |
| Conector → Risk Engine | Risk Engine lenta, eventos fora de ordem | publicação assíncrona com fila limitada; armazém só aceita snapshot mais novo | 01, 02 |
| App → API | retry do app, clique duplo | Idempotency-Key com hash do pedido; 409 enquanto processa | 03 |
| API → Risk Engine | gasto duplo, decisão repetida | reserva atômica por conta; decisão idempotente pelo id da transação | 02 |
| API → broker | queda entre gravar e publicar | transactional outbox + relay | 03 |
| Saga → bancos | queda no meio, crédito recusado | estado gravado por passo, compensações, pivô, chave por passo | 04 |
| Saga → ledger | desbalanceado, duplicado, concorrente | tipo validado, chave idempotente, versão otimista | 05 |
| Banco → receptor | forjado, repetido, atrasado, rajada | HMAC + janela anti-replay, inbox, versão, 503 com fila limitada, DLQ | 06 |
| Fim do dia | o que escapou | reconciliação contra o extrato do banco | 07 |

---

## 4. Contratos entre serviços

### 4.1 `SaldoLido` (conector → Risk Engine)

`POST /v1/ingestao/saldos`

```json
{ "id_evento": "aurora:ana-001:1735740922665189876", "banco": "aurora", "conta": "ana-001",
  "disponivel_centavos": 150000, "lido_em": "2027-01-04T17:02:11.665Z" }
```

Resposta `202 {"aceito": true|false}`. `false` quando o snapshot é duplicado ou mais velho que o guardado.

### 4.2 Decisão de risco (API de pagamentos → Risk Engine)

`POST /v1/decisoes`

```json
{ "id_transacao": "pg-1d92ad4b6987fa03", "banco": "aurora", "conta": "ana-001", "valor_centavos": 12000, "destino": "loja" }
```

Resposta:

```json
{ "id_transacao": "pg-1d92ad4b6987fa03", "decisao": "APROVADA", "id_reserva": "2547e8b7-...",
  "motivos": [{ "codigo": "SALDO_OK", "descricao": "disponível R$ 1.500,00, já comprometido R$ 0,00" }] }
```

`decisao` ∈ `APROVADA | NEGADA | EM_REVISAO`. Códigos de motivo: `SALDO_OK`, `SALDO_INSUFICIENTE`, `SEM_DADO`, `DADO_VELHO`, `LIMITE_POR_TRANSACAO`, `VELOCIDADE`, `VALOR_ALTO`.

Encerramento de reserva: `POST /v1/reservas/{id}/encerrar`. Auditoria: `GET /v1/auditoria?banco=&conta=`.

### 4.3 Pagamento (app → API de pagamentos)

`POST /v1/pagamentos` com cabeçalho `Idempotency-Key`

```json
{ "banco": "aurora", "conta": "ana-001", "valor_centavos": 12000, "destino": "loja" }
```

| Status | Quando |
|---|---|
| 201 | criado, ou repetição de um pedido já concluído (mesma resposta) |
| 400 | sem `Idempotency-Key` ou corpo inválido |
| 409 | mesma chave ainda em processamento |
| 422 | mesma chave com outro corpo |

### 4.4 Evento de pagamento (outbox → Kafka)

Tópico `pagamentos.eventos`, chave da mensagem = id do pagamento.

```json
{ "id": "PagamentoAprovado:pg-...", "tipo": "PagamentoAprovado", "pagamento_id": "pg-...",
  "ocorrido_em": "2027-01-04T17:05:00Z", "dados": { "banco": "aurora", "conta": "ana-001", "valor_centavos": 12000, "referencia": "E2E...", "status": "APROVADO" } }
```

Tipos: `PagamentoAprovado`, `PagamentoNegado`, `PagamentoEmRevisao`, `PagamentoLiquidado`, `PagamentoRejeitado`.

### 4.5 Conector (saga → conector)

- `GET /v1/contas/{banco}/{conta}/saldo` → `{banco, conta, disponivel_centavos, lido_em}`
- `POST /v1/pagamentos` `{banco, conta, centavos, destino, referencia}` → `201 {banco, id_no_banco, status}`

Falhas em Problem Details: `503 banco-indisponivel`, `503 banco-protegido` (disjuntor ou anteparo), `422 recusado-pelo-banco`, `504 resultado-desconhecido` (POST sem resposta em banco sem idempotência).

### 4.6 Webhook de status (banco → receptor)

`POST /webhooks`, cabeçalho `X-Assinatura: t=<unix>,v1=<hex(HMAC-SHA256(segredo, t + "." + corpo))>`

```json
{ "id_evento": "evt-aur-00017-v3", "banco": "aurora", "pagamento_id": "aur-00017", "referencia": "E2E...",
  "status": "LIQUIDADO", "versao": 3, "ocorrido_em": "2027-01-04T17:05:03Z" }
```

Respostas do receptor: `202` aceito, `200` duplicata, `401` assinatura inválida ou fora da janela de 5 min, `400` corpo inválido, `503 + Retry-After` fila cheia.

### 4.6.1 Resultado do banco (receptor → API de pagamentos)

`POST /v1/pagamentos/resultados`, enviado pelo receptor só para os status finais:

```json
{ "referencia": "E2E...", "status": "LIQUIDADO", "motivo": null }
```

| Status | Quando | O receptor |
|---|---|---|
| 200 | aplicado, ou repetição de um resultado já aplicado; corpo `{pagamento_id, status, efeito}` | segue |
| 400 | status diferente de LIQUIDADO/REJEITADO ou referência vazia | tenta de novo e manda para a DLQ |
| 404 `referencia-desconhecida` | nenhum pagamento com essa referência | DLQ direto (`ErrDefinitivo`) |
| 409 `resultado-conflitante` | contradiz o resultado anterior (LIQUIDADO depois de REJEITADO) | DLQ direto (`ErrDefinitivo`) |
| 503 `reserva-pendente` + `Retry-After: 5` | status gravado, mas a Risk Engine não encerrou a reserva | tenta de novo; a repetição só encerra a reserva |

A API move o pagamento e grava o evento `PagamentoLiquidado` ou `PagamentoRejeitado` na outbox, numa transação, e só depois chama `POST /v1/reservas/{id}/encerrar` na Risk Engine (404 lá = já encerrada, tratado como feito).

### 4.7 Exportação do ledger (ledger → reconciliação)

CSV `data;referencia;descricao;valor_centavos` (negativo = saída de dinheiro da conta do banco).

### 4.8 Extrato (banco → reconciliação)

ISO 20022 `camt.053.001.08`, subconjunto: `Ntry/NtryRef`, `Ntry/Amt@Ccy` (só o `Amt` filho direto do `Ntry`; mais de duas casas decimais é erro), `Ntry/Sts` ou `Ntry/Sts/Cd` (obrigatório; só `BOOK` entra na conciliação), `Ntry/CdtDbtInd`, `BookgDt/Dt`, `NtryDtls/TxDtls/Refs/EndToEndId`, `AddtlNtryInf`. Servido pelo simulador em `GET /{banco}/extratos/{AAAA-MM-DD}?conta=`.

---

## 5. Os exemplos

### 00 · Bancos simulados (Go)

**Objetivo.** Dar aos outros exemplos algo que falha de verdade, com as manias de cada banco, para que resiliência seja testada e não decorativa.

**Caso de uso.** Testar o conector contra um banco legado cujo sandbox vive fora do ar, não simula "executei e a resposta se perdeu" e não deixa mudar a latência.

**Os três bancos.**

| | Aurora | Borealis | Cerrado |
|---|---|---|---|
| Estilo | REST moderno | Open Banking internacional | legado |
| Dinheiro | centavos inteiros | `"123.45"` | `"123,45"` |
| Saldo | um valor | `booked` e `available` | um valor, sem data |
| Erros | HTTP correto | HTTP correto | **HTTP 200 sempre**, erro no campo `codigo` (51, 97, 99, 94, 30, 25) |
| Pagamento | síncrono, 201 | assíncrono, 202, resultado só por webhook | síncrono, protocolo |
| Repetir POST | seguro (`Idempotency-Key`) | **duplica** | seguro (NSU) |
| Descobrir se pagou | repetir | `GET /payments?endToEndId=` | `GET /cerrado/consulta?nsu=` (desfecho original em `codigo_original`; 25 = NSU desconhecido). Repetir com o NSU devolve 94, que só diz "já recebido" |

**Caos configurável por banco** (`PUT /admin/caos/{banco}`): latência + jitter, taxa de erro, taxa de travamento (segura a conexão até o cliente desistir), limite por segundo (token bucket → 429 com `Retry-After` ou código 97), e **taxa de resposta perdida** (executa o handler e descarta a resposta).

**Caos dos webhooks:** duplicado, fora de ordem, assinatura inválida, atraso. Entrega com retry do lado do banco (três tentativas).

**Outros recursos.** Contas iniciais fixas, extrato camt.053 com uma tarifa não solicitada, contagem de requisições por banco (usada nas demos), `GET /admin/pagamentos`.

**Arquivos.** `simulador/caos.go`, `servidor.go`, `bancos.go`, `webhooks.go`, `extrato.go`, `cmd/bancos/main.go`.

**Testes (8).** Consulta por NSU devolve o desfecho original, decimal sem float, idempotência da Aurora, duplicação do Borealis, erro com HTTP 200 do Cerrado, limite por segundo, assinatura muda com o corpo, caos de webhook duplica e desordena, extrato contém tarifa sem EndToEndId.

**Exercícios.** Janela de manutenção; quarto banco com OAuth2 client credentials; falhas em ondas com cadeia de Markov.

---

### 01 · Conector bancário resiliente (Go)

**Objetivo.** Traduzir três APIs para uma linguagem só e proteger a plataforma (e os bancos) quando eles ficam lentos, caem ou respondem pela metade.

**Caso de uso.** Pico de sexta: o Cerrado responde em 8 s e, sem proteção, derruba o conector inteiro; ao mesmo tempo, o Borealis executa um pagamento e perde a resposta, e um retry cego paga duas vezes.

**Técnicas.**

- **Ports & Adapters + camada anticorrupção:** porta `Banco` (`LerSaldo`, `Pagar`, `PagamentoIdempotente`) e porta opcional `Consultavel`; um adaptador por banco traduz formato, dinheiro e erros.
- **Classificação de falha:** `Transitoria` (o banco não executou), `Definitiva` (repetir não adianta), `Ambigua` (POST enviado e sem resposta). Conexão recusada no dial é transitória mesmo em POST.
- **Decoradores de resiliência** (padrão Decorator), de fora para dentro: métricas → retry (backoff exponencial com full jitter, respeita `Retry-After`, não dorme além do prazo) → resolver ambiguidade (consulta por referência antes de repetir em banco sem idempotência) → disjuntor (fechado/aberto/meio-aberto; só falhas do banco contam) → limitador (token bucket) → anteparo (bulkhead, falha rápido) → timeout por tentativa.
- **Prazo total** vindo do chamador no `context`; timeout por tentativa por dentro.
- **Publicação do saldo para a Risk Engine** com fila limitada: cheia, descarta e conta; nunca bloqueia a leitura.
- **Código 94 do Cerrado** (NSU já recebido) não é sucesso: o adaptador consulta o desfecho do pedido original pelo NSU e devolve o resultado verdadeiro; na dúvida, falha ambígua (504 `resultado-desconhecido` se persistir).
- **Latências em janela circular** de 4.096 amostras por operação: memória fixa num serviço que roda por dias, percentis exatos sobre as chamadas recentes.
- **Problem Details** com `type` distinto para cada classe de falha; **W3C traceparent** propagado aos bancos e aos logs (`slog` em JSON); métricas no formato texto do Prometheus em `/metrics`.

**Degraus** (escolhidos por `-degrau` ou pela demo): 1 ingênuo · 2 timeout + retry para tudo · 3 retry com critério + resolução de ambiguidade + disjuntor + anteparo · 4 degrau 3 + limitador.

**Cenários da demo e resultados observados.**

| Cenário | Degrau 1 | Degrau 2 | Degrau 3 | Degrau 4 |
|---|---|---|---|---|
| A. Aurora trava 5% (200 leituras) | 191 ok, p99 2,0 s | 200 ok, p99 ~0,39 s | 200 ok | 200 ok |
| B. Borealis perde 15% das respostas (100 pagamentos) | 18 desconhecidos | **26 pagamentos duplicados** | 0 duplicados | 0 duplicados |
| C. Cerrado 100% fora (300 leituras) | 300 chamadas ao banco | **1.200 chamadas** | 20 chamadas (disjuntor) | 20 chamadas |
| D. Rajada de 40 no Cerrado (limite 10/s) | 10 ok | 11 ok, 129 chamadas | 10 ok (disjuntor abre por 429) | **40 ok** |

**Arquivos.** `conector/` (tipos, falhas, trace), `adaptadores/` (comum, três bancos), `resiliencia/` (decorado, políticas, disjuntor e resolver, montagem e métricas), `api/` (HTTP, publicador), `cmd/conector`, `cmd/demo`.

**Testes (18).** Memória das métricas limitada com percentis corretos; 94 de um pagamento recusado não é sucesso; 94 sem consulta possível é ambíguo; retry só do seguro (5 casos), retry não dorme além do prazo, jitter dentro do teto, disjuntor abre, testa e fecha com relógio falso, disjuntor ignora erro de cliente, anteparo recusa excedente, limitador espalha chamadas; contratos dos adaptadores contra o simulador (saldo disponível do Borealis, códigos do Cerrado, NSU duplicado, POST ambíguo, Retry-After); API publica o saldo e devolve traceparent; falhas viram Problem Details.

**Limites.** Retry em várias camadas multiplica tráfego; disjuntor por falhas seguidas é ruim com pouco tráfego; timeout único para tudo.

**Exercícios.** Disjuntor por taxa em janela; orçamento de retry; hedged requests; OpenTelemetry SDK com Grafana; publicar no Redpanda com franz-go.

---

### 02 · Risk Engine (Java 25)

**Objetivo.** Receber os saldos lidos pelo conector e decidir, a cada pagamento, se a conta pode gastar aquele valor agora, com segurança sob concorrência, dado velho e banco lento.

**Caso de uso.** A Ana tem R$ 1.000. O saldo foi lido às 14:02:11. Às 14:05 ela dispara dois pagamentos de R$ 800 ao mesmo tempo; às 14:20 chega um terceiro e o saldo guardado tem 18 minutos.

**Fluxo da decisão.**

1. **Idempotência ("single flight"):** o mesmo `id_transacao` recebe a mesma decisão; pedidos simultâneos com o mesmo id esperam o mesmo `CompletableFuture`.
2. **Frescor:** snapshot com mais de 2 min dispara leitura no conector, com **orçamento de 300 ms**; se não responder, segue com o snapshot velho (se houver).
3. **Sem dado confiável:** aplica o **modo de falha** da política (`FECHADA` nega, `ABERTA` aprova sem reserva, `REVISAO` manda para análise).
4. **Regras como dados** (records de uma interface selada): `LimitePorTransacao`, `Velocidade`, `DadoFresco`, `RevisaoAcimaDe`. Resultado `Passou | Reprovou | Duvida`.
5. **Reserva atômica:** saldo do banco − reservas abertas ≥ valor, checado e gravado dentro de `ConcurrentHashMap.compute` por conta.
6. **Modo sombra:** a política desafiante é avaliada antes, sem efeito; a auditoria registra as divergências.
7. **Auditoria append-only:** pedido, decisão, versão da política, saldo usado e sua data, decisão desafiante, duração.

**Tipos.** `Decisao` selada (`Aprovada`, `Negada`, `EmRevisao`) com `switch` exaustivo; `Politica` versionada; `SnapshotDeSaldo` com `lidoEm`; `Motivo` com código estável.

**Ingestão.** O armazém só aceita snapshot mais novo que o guardado ("o último que chegou não é o mais recente").

**Adaptadores.** HTTP com `com.sun.net.httpserver` e **virtual thread por requisição**; cliente do conector com `java.net.http` e timeout igual ao orçamento; JSON mínimo escrito à mão (em produção, Jackson); armazém, auditoria e leitor falso em memória.

**Cenários da demo e resultados observados.**

| Cenário | Resultado |
|---|---|
| 1. 50 × R$ 80 simultâneas em conta de R$ 1.000 | ingênuo (check-then-act com ConcurrentHashMap): **50 aprovadas, R$ 4.000**; reserva atômica: **12 aprovadas, R$ 960** |
| 2. Mesmo pedido 5 vezes ao mesmo tempo | 1 decisão, 1 reserva |
| 3. Frescor e orçamento | saldo de 10 min + conector rápido → relê e usa R$ 450; conector lento → aprova com o saldo de 10 min em 300 ms; saldo de 40 min → `EM_REVISAO DADO_VELHO`; sem saldo → `EM_REVISAO SEM_DADO` |
| 4. Ingestão fora de ordem | a leitura atrasada é descartada |
| 5. Modo sombra (v2 limite R$ 3.000 × v1 R$ 5.000) | 3 divergências listadas, sem efeito na decisão |

**Integração verificada.** Simulador + conector (`-risk`) + Risk Engine rodando juntos: o conector leu e publicou R$ 1.500; a Risk Engine aprovou R$ 1.200 com reserva e negou R$ 500 em seguida por saldo comprometido.

**Arquivos.** `dominio/` (Tipos, Decisao, Regra, Politica), `aplicacao/` (Portas, Reservas, MotorDeRisco, MotorIngenuo, AvaliadorDeRisco), `adaptadores/` (EmMemoria, Http, Json), `RiskEngineApp`, `RiskEngineDemo`.

**Testes (10).** Sem gasto duplo com 200 pedidos em virtual threads; idempotência; encerrar reserva devolve saldo; modos de falha; releitura de dado velho; limite e velocidade com relógio ajustável; sombra registra divergência; fora de ordem; API HTTP de ponta a ponta; JSON ida e volta.

**Limites.** Reservas em memória não escalam para várias réplicas (levar para `UPDATE` condicional no Postgres ou script no Redis); ingestão por HTTP (levar para Kafka); entre a liquidação e o encerramento da reserva o valor é descontado duas vezes, erro para o lado seguro.

**Exercícios.** Regra `ContaNova`; expiração de reservas; reservas e armazém em Postgres; política carregada de arquivo com recarga; ingestão por Kafka com commit manual e medição de lag.

---

### 03 · API de pagamentos (Java 25 + Spring Boot)

**Objetivo.** Receber o pedido do app, consultar a Risk Engine, gravar o pagamento e avisar a plataforma, permitindo repetições seguras e sem perder eventos.

**Caso de uso.** O app repete o POST três vezes por causa do 4G; o serviço reinicia num deploy entre gravar o pagamento e publicar o evento.

**Técnicas.**

- **Idempotency-Key com hash do pedido.** Estados: nova → em andamento → concluída (resposta guardada na mesma transação do pagamento); mesma chave com outro corpo = 422; em andamento = 409; em andamento há mais de 30 s = abandonada, assumida pelo próximo.
- **Id do pagamento derivado da chave**, para que a Risk Engine (também idempotente) devolva a mesma reserva numa repetição.
- **Nenhuma chamada remota dentro da transação.**
- **Transactional outbox:** pagamento, evento e conclusão da chave numa transação só.
- **A repetição devolve a primeira resposta:** status e motivo vêm da resposta guardada com a chave, não do estado atual (que é o que `GET` mostra). Uma chave liberada entre o INSERT recusado e a leitura é tentada de novo, sem 500.
- **Relay** "pelo menos uma vez", que para no evento que falhou para preservar a ordem.
- **Máquina de estados** do pagamento no domínio (`CRIADO → APROVADO → [ENVIADO →] LIQUIDADO`, `NEGADO`, `EM_REVISAO`, `REJEITADO`) e **controle otimista** por versão. Ninguém marca `ENVIADO` neste repositório, então o resultado do banco leva de `APROVADO` direto ao fim.
- **Resultado do banco** (`RegistrarResultadoDoBanco`): move o pagamento pela referência com controle otimista (até 3 tentativas), grava o evento na outbox na mesma transação e, depois do commit, encerra a reserva na Risk Engine. Repetir é seguro; Risk Engine fora do ar vira 503 e a repetição só encerra a reserva.
- No app-spring: `JdbcClient` com SQL explícito, `TransactionTemplate`, `RestClient` com timeout, `KafkaTemplate` com chave = id do pagamento e envio confirmado, `@Scheduled(fixedDelay)`, `ProblemDetail`, virtual threads no Tomcat, **Spring Modulith** verificando os pacotes `api`, `persistencia`, `integracao` e `configuracao`, perfis `postgres` e `kafka`.

**Cenários da demo do núcleo e resultados observados.**

| Cenário | Resultado |
|---|---|
| 1. App repete 3 vezes | sem idempotência: 3 pagamentos; com chave: 1 pagamento, respostas iguais |
| 2. Chave reaproveitada com outro valor | 422 |
| 3. 10 requisições simultâneas, mesma chave | 1 × 201, 9 × 409, 1 pagamento |
| 4. Queda depois do INSERT | escrita dupla: 1 pagamento, 0 eventos; outbox: o relay publica ao reiniciar |
| 5. Broker fora do ar | API responde 201; relay publica quando o broker volta |
| 6. Falha no meio da transação | rollback desfaz tudo; repetição com a mesma chave cria 1 pagamento e 1 evento |
| 7. O banco avisa o resultado (webhook, 06) | sem aviso: APROVADO e reserva aberta; LIQUIDADO fecha a reserva; repetido 2 vezes: 1 evento; REJEITADO libera a reserva; LIQUIDADO depois de REJEITADO: conflito; Risk Engine fora: 503, status gravado, a repetição encerra |

**Esquema (app-spring).** Tabelas `pagamento` (com `versao` e `referencia` única), `chave_idempotencia` (PK na chave), `outbox` (identidade `posicao` para ordem, `publicado_em`).

**Arquivos.** `nucleo/` (dominio, aplicacao, adaptadores em memória com transação commit/rollback, demo); `app-spring/` (controller, Jdbc, ParaJson, Integracoes, Composicao, `schema.sql`, `application.yml`).

**Testes.** Núcleo (12): `CriarPagamentoTest` (6: idempotência, validações 400/422, negado também gera evento, relay com broker falhando, controle otimista, transições inválidas) e `RegistrarResultadoDoBancoTest` (6: liquida e encerra a reserva, repetição sem efeito duplicado, rejeitado libera a reserva, Risk Engine fora do ar, conflito, validações). App-spring (6): idempotência e outbox com JDBC/H2 real, repetição horas depois devolve o corpo da primeira resposta mesmo com o pagamento já LIQUIDADO, chave liberada entre o INSERT e o SELECT (reproduzida com um proxy do `JdbcClient`), resultado do banco pelo controller com JDBC (200, repetição, 409, 404), verificação do Spring Modulith, e o cliente da Risk Engine com `MockRestServiceServer` (404 ao encerrar = feito, 503 = erro).

**Limites.** Outbox sem consumidor é desperdício; chave gerada no servidor não protege; retenção das chaves precisa ser definida.

**Exercícios.** Pedido de encerramento da reserva na outbox, para a reserva não depender das tentativas do receptor; relays concorrentes com `FOR UPDATE SKIP LOCKED`; Flyway + Testcontainers; OpenAPI + Pact.

---

### 04 · Saga de transferência (Java 25 + Temporal)

**Objetivo.** Mover dinheiro entre dois bancos passando por sistemas sem transação comum, indo até o fim ou desfazendo o que foi feito, mesmo se o processo morrer no meio.

**Caso de uso.** R$ 200 da Ana da Aurora para o Borealis: o crédito é recusado (conta encerrada) depois do débito; ou o serviço é reciclado entre o débito e o crédito.

**Passos.**

| # | Passo | Natureza | Compensação |
|---|---|---|---|
| 1 | reservar na Risk Engine | compensável | liberar reserva |
| 2 | debitar a origem | compensável | estornar |
| 3 | creditar o destino | **pivô** | — |
| 4 | lançar no ledger | repetível | — |
| 5 | encerrar a reserva | repetível | — |

**Técnicas.** Orquestrador com **estado gravado depois de cada passo**; **chave de idempotência por passo** (`sagaId:passo`); retomada de sagas inacabadas; retry com backoff; compensação em ordem inversa, também com retry; estado `FALHOU` quando a compensação não dá certo; depois do pivô, só para a frente. **Falha ambígua** (a operação aconteceu e a resposta se perdeu): o débito é estornado pela chave do passo, não pelo id devolvido (estorno de débito inexistente não faz nada e anula a chave), e o crédito, que é o pivô, é consultado pela chave antes de decidir entre seguir e compensar. No app-temporal, o mesmo fluxo como workflow: `Saga` com compensações registradas, dois stubs de atividade (antes do pivô, com `setDoNotRetry(FalhaDefinitiva)`; depois, repetindo por até um dia), `@QueryMethod` para o histórico.

**Cenários da demo do núcleo e resultados observados.**

| Cenário | Resultado |
|---|---|
| 1. Crédito com 2 falhas transitórias | CONCLUIDA; saldos R$ 1.300 / R$ 700; reserva encerrada |
| 2. Destino recusa | COMPENSADA; saldos restaurados; reserva liberada |
| 3. Queda depois do débito | ingênua: R$ 200 somem sem registro; orquestrada: retomada conclui, sem debitar duas vezes (2 operações no banco) |
| 4. Ledger fora do ar depois do pivô | fica EM_ANDAMENTO, nada desfeito; ao voltar, retomada conclui |

**Arquivos.** `nucleo/` (Portas, Transferencia com o estado, Orquestrador, SagaIngenua, Falsos, SagaDemo); `app-temporal/` (Contratos, TransferenciaWorkflowImpl, AtividadesImpl, TemporalDemo).

**Testes.** Núcleo (9): caminho feliz, compensação, saldo insuficiente, **queda em cada um dos 5 passos seguida de retomada** (nunca debita ou credita duas vezes), falha depois do pivô, débito ambíguo é estornado, crédito ambíguo que aconteceu conclui, crédito que não aconteceu compensa e não entra depois, estorno antes do débito anula a chave. App-temporal (4), com `TestWorkflowEnvironment` em memória: caminho feliz com falhas transitórias, falha definitiva compensa sem repetir, débito com resposta perdida estornado pela chave, crédito com resposta perdida confirmado pela consulta.

**Limites.** Sagas não têm isolamento (por isso a reserva vem antes); compensação pode falhar; repositório de sagas do núcleo é em memória; a reserva ainda é liberada pelo id (o mesmo problema ambíguo, do lado da Risk Engine); anular a chave depende de o banco oferecer isso, senão quem fecha a conta é a reconciliação.

**Exercícios.** Prazo da transferência (timer); versão coreografada com o mesmo teste de queda; atividades chamando o conector e a Risk Engine de verdade; versionamento de workflow com `Workflow.getVersion`.

---

### 05 · Ledger de dupla entrada (Rust)

**Objetivo.** Registrar cada centavo movimentado de forma auditável, reconstruível e à prova dos erros mais comuns.

**Caso de uso.** A auditoria pergunta quanto a plataforma devia à Ana num momento específico, e por quê.

**Técnicas.**

- **Dupla entrada:** em todo lançamento, débitos = créditos; a soma de controle de todas as contas é sempre zero. Contas com natureza (`Ativo`, `Passivo`, `Receita`) e flag de "pode ficar negativa".
- **"Parse, don't validate":** `LancamentoBalanceado` só nasce por `LancamentoBalanceado::novo`, que valida; `Ledger::registrar` só aceita esse tipo, então um lançamento não validado não compila como argumento.
- **Newtype `Centavos`** com soma verificada (estouro vira erro).
- **Event sourcing:** eventos `ContaAberta` e `LancamentoRegistrado` num log só de acréscimo; estado recalculado por replay; extrato como projeção.
- **Armazém com versão esperada** (controle otimista): em memória e em arquivo (uma linha por evento, append + `fsync`). Ao abrir, a cauda cortada por uma queda é reparada: um evento inteiro sem `\n` é mantido e o `\n` completado; lixo é truncado, para a próxima gravação não ser colada nele. Falha de disco é `ErroDoArmazem::Disco`, separada do conflito de versão.
- **Idempotência** pela chave do lançamento.
- **Exportação CSV** para a reconciliação.

**Cenários da demo e resultados observados.** Contas e depósito de R$ 1.500; três pagamentos, um com tarifa de R$ 1,50 (três partidas); lançamento desbalanceado recusado; repetição com a mesma chave → `JaRegistrado`; pagamento maior que o saldo recusado; dois processos na mesma versão → o segundo recebe `Conflito(ConflitoDeVersao)`, relê e é recusado por saldo; replay do arquivo (7 eventos) dá os mesmos saldos e soma de controle zero; exportação CSV.

**Arquivos.** `src/dinheiro.rs`, `lancamento.rs`, `eventos.rs`, `armazem.rs`, `ledger.rs`, `lib.rs`, `main.rs`, `tests/propriedades.rs`.

**Testes (13).** Unitários (9): formatação, estouro, desbalanceado, várias partidas balanceadas, eventos ida e volta em texto, linha cortada não engole a próxima gravação, última linha válida sem quebra é mantida, corte no meio de um acento não impede de abrir, falha de disco não vira conflito. **Propriedades** (4), com gerador xorshift e semente na mensagem: soma de controle sempre zero (300 sequências), nenhum cliente negativo (300), replay igual ao estado (100), registrar duas vezes = uma (100).

**Limites.** Um stream só serializa as gravações; replay completo a cada carga; uma moeda só.

**Exercícios.** Saldo em uma data; API HTTP com axum usada pela saga; trocar por proptest e ver o shrinking; snapshots a cada 1.000 eventos.

---

### 06 · Receptor de webhooks (Go)

**Objetivo.** Transformar avisos de status que chegam duplicados, fora de ordem, em rajada e às vezes forjados num estado confiável, com um efeito por evento.

**Caso de uso.** EM_PROCESSAMENTO, LIQUIDADO e LIQUIDADO de novo, com o primeiro chegando por último, e um LIQUIDADO falso para um pagamento rejeitado.

**Técnicas.**

- **HMAC-SHA256** sobre o corpo cru, comparação em tempo constante (`hmac.Equal`), **janela de 5 min** contra replay (conferida depois da assinatura), **vários segredos** para rotação.
- **Inbox** por id do evento: duplicata responde 200.
- **Fila interna limitada + trabalhadores:** fila cheia → `503 + Retry-After` (backpressure) e o id sai da inbox para a reentrega entrar.
- **Ordem por versão:** evento com versão menor ou igual é obsoleto; **máquina de estados** recusa transições impossíveis; eventos obsoletos não disparam efeito.
- **Retry do efeito e fila de mensagens mortas** com reprocessamento (`POST /admin/dlq/reprocessar`).
- **Efeito ligado à API de pagamentos** (`DestinoAPI`): LIQUIDADO e REJEITADO viram `POST /v1/pagamentos/resultados` (contrato 4.6.1); 404 e 409 são `ErrDefinitivo` e vão direto para a DLQ; o resto é repetido. Flag `-api` (padrão `http://localhost:8084`; vazio = só registrar).
- Limite de tamanho do corpo; métricas por resultado.

**Cenários da demo e resultados observados.**

| Cenário | Ingênuo | Robusto |
|---|---|---|
| Tempestade: 200 pagamentos, 553 requisições (30% duplicadas, 40% fora de ordem, 10 forjados, 5 replays) | 551 efeitos, **~95 status finais errados**, forjados e replays aceitos | 400 aceitos, 123 duplicatas, ~85 obsoletos, 30 recusados; ~310 efeitos; 1 errado por causa da DLQ; **0 errados** depois de reprocessar |
| Backpressure: 300 eventos, fila de 50, 8 trabalhadores, efeito de 10 ms | — | 5 rodadas de reentrega com 503; 150 de 150 liquidados, nada perdido |

**Arquivos.** `receptor/assinatura.go`, `estado.go`, `processador.go` (inbox, processador, DLQ), `api.go` (efeito que avisa a API de pagamentos), `http.go` (receptor e versão ingênua), `cmd/receptor`, `cmd/demo`.

**Testes (7).** Assinatura (válida, rotação, corpo alterado, segredo errado, replay, cabeçalho quebrado); estados ignoram atrasado e recusam transição inválida; tempestade termina no estado certo; falha persistente vai para a DLQ e sai depois; `DestinoAPI` só chama a API para status finais e classifica as respostas (2xx, 404/409 definitivos, 5xx repetíveis) contra um `httptest.Server`; falha definitiva vai para a DLQ sem gastar tentativas.

**Limites.** Inbox, estados e fila em memória.

**Exercícios.** Métrica de idade do evento; respeitar o `Retry-After` do 503 da API reagendando o evento; inbox em Postgres com `ON CONFLICT DO NOTHING`; roteamento por hash do pagamento.

---

### 07 · Reconciliação (Rust)

**Objetivo.** Cruzar o extrato oficial do banco com o ledger e produzir a lista de pendências para investigação.

**Caso de uso.** Extrato da Aurora do dia 4 com 7 linhas e ledger com 9 lançamentos, cobrindo cada tipo de divergência.

**Técnicas.**

- **Leitor camt.053 em streaming:** tokenizador mínimo sobre `BufRead`, pilha de elementos, cada `Ntry` emitido por callback ao fechar; valores para centavos sem float; moeda diferente de BRL é erro.
- **Conciliação em etapas**, cada uma sobre o que sobrou da anterior: 1 exata (EndToEndId, com índice por referência, O(n+m)); divergência de valor quando a referência bate e o valor não; 2 tolerante (mesmo valor, data ±1 dia); 3 em lote (soma de 2 a 4 lançamentos do mesmo dia e sinal, com busca limitada); depois, só no banco e só no ledger. Lançamento com `Sts` diferente de `BOOK` (pendente) fica fora das etapas e sai como pendência própria, "não contabilizado no banco".
- **Datas sem crate** (algoritmo civil de Hinnant).
- CLI com `--falhar-se-divergir` (código de saída 2, para jobs) e `--gerar N` (extrato sintético para medir o streaming).

**Resultado com os dados de exemplo.** 3 exatos, 1 tolerante (depósito do dia 3 sem referência), 1 em lote (3 pagamentos = "LOTE PIX"), 1 divergência de valor (R$ 25,50 × R$ 25,00), 1 só no banco (tarifa de R$ 12,90), 1 só no ledger (pagamento não liquidado): **5 conciliados, 3 pendências**. Extrato sintético de 108 MB / 500 mil linhas lido em ~1,5 s.

**Arquivos.** `src/camt053.rs`, `conciliar.rs`, `ledger_csv.rs`, `lib.rs`, `main.rs`, `tests/dados_de_exemplo.rs`, `dados/extrato-aurora-2027-01-04.xml`, `dados/ledger-aurora-2027-01-04.csv`.

**Testes (10).** Status pendente não concilia (nos dois formatos de `Sts`); `Sts` lido nos dois formatos e exigido; moeda dos detalhes não conta; mais de duas casas decimais é recusado; datas e ano bissexto; lançamento com tag quebrada em linhas e entidade XML; moeda recusada; cada etapa pega o seu caso; divergência de valor; ponta a ponta com os arquivos de exemplo.

**Limites.** Tokenizador não cobre CDATA nem prefixos de namespace; etapa em lote é exponencial no pior caso; a conciliação guarda as linhas lidas em memória.

**Exercícios.** Relatório CSV com ação sugerida; reconciliar o extrato do simulador com a exportação do ledger de verdade; trocar por quick-xml e medir; reconciliação contínua com camt.052.

---

## 6. Documentação HTML

| Página | Conteúdo |
|---|---|
| `docs/index.html` | mapa do fluxo, cartões dos exemplos com progresso salvo no navegador, por que três linguagens, como rodar |
| `docs/ponta-a-ponta.html` | diagrama de contêineres (C4 nível 2), sequência completa de um pagamento, tabela de garantias por salto, traceparent e EndToEndId, como subir tudo junto |
| `docs/00-...07-*.html` | uma página por exemplo, na ordem: caso de uso → onde fica → diagramas → conceitos → antes/depois → simulador → saída da demo → limites → na vida real → exercícios → entrevista → rodando |

**Diagramas:** 56 diagramas Mermaid (fluxogramas, sequência, estados, C4), carregados do jsDelivr, com o texto legível mesmo sem rede.

**Simuladores interativos:** disjuntor com retry por degrau (01); gasto duplo e árvore de decisão de frescor (02); idempotência e outbox com queda do processo (03); saga por cenário de falha, ingênua × com estado (04); embaralhamento de webhooks (06).

**Conferência:** `scripts/docs.py` confere que os trechos de código e as saídas mostradas batem com o fonte e com `docs/saidas/`, que os links resolvem, que cada página tem navegação e pelo menos dois diagramas, e que índice e README apontam para todas. `scripts/capturar_saidas.sh` roda as demos e regrava as saídas.

---

## 7. Como rodar

```bash
make demos                    # todas as demos, sem rede nem Docker
make testes                   # Go (-race), Java (núcleos), Rust (+ clippy) e páginas
./mvnw -Pframeworks verify    # Spring Boot e Temporal
docker compose up -d          # Postgres, Redpanda, Temporal, Grafana/OpenTelemetry
python3 scripts/docs.py       # confere as páginas
```

**Requisitos:** Go 1.25+, **JDK 25** (exigido pelo `maven-enforcer-plugin`; `.sdkmanrc` e `.java-version` na raiz), Rust 1.85+, Python 3.10+, Docker opcional.

**Estrutura de build:** um `go.mod` na raiz para os módulos Go; um workspace Cargo para os dois crates Rust; um POM agregador para os módulos Java (perfil padrão: núcleos; perfil `frameworks`: app-spring e app-temporal). Versões centralizadas no POM raiz: JUnit 5.13.4, Spring Boot 4.0.0, Spring Modulith 2.0.0, Temporal 1.30.0.

**CI** (`.github/workflows/ci.yml`): jobs `go`, `java-nucleos`, `java-frameworks` (separado), `rust` e `docs`, com Temurin 25.

---

## 8. Estado da verificação

| Parte | Verificado antes da entrega | Como |
|---|---|---|
| Go: simulador, conector, webhooks | sim | `gofmt`, `go vet`, `go test -race`, demos |
| Rust: ledger, reconciliação | sim | `cargo test` (23), `cargo clippy -D warnings`, demos |
| Java: núcleos 02, 03, 04 | sim | em 2027-01-01, com JDK 25 e o JUnit de verdade: `./mvnw verify` passa os 31 testes e as três demos reproduzem `docs/saidas/` (fora ids e tempos) |
| Integração 00 + 01 + 02 | sim | três processos conversando por HTTP |
| Páginas HTML | sim | Chrome headless com o Mermaid 11: 56 diagramas renderizados sem erro em 2027-01-01 (eram 25 na entrega), simuladores clicados |
| POMs, compose e CI | parcial | XML e YAML válidos |
| `app-spring`, `app-temporal` | sim | em 2027-01-01, com JDK 25 e o Maven Central: `./mvnw -Pframeworks verify` compila sem avisos e passa os 10 testes (6 do Spring, 4 do Temporal) |
| `docker-compose.yml` | **não** | ambiente sem Docker |

**Pendências conhecidas.**

1. ~~Compilar o perfil `frameworks` com JDK 25 e acesso ao Maven Central.~~ Feito em 2027-01-01, sem ajustes. Falta rodar o `docker-compose.yml` numa máquina com Docker.
2. ~~Ligar o receptor de webhooks (06) à API de pagamentos (03) para marcar o pagamento como liquidado e encerrar a reserva na Risk Engine (02).~~ Feito em 2027-01-01: `RegistrarResultadoDoBanco` no 03, `POST /v1/pagamentos/resultados` no app-spring e `DestinoAPI` no 06, com testes nos três níveis e o cenário 7 da demo. Não rodou com os três processos juntos, porque o app-spring em modo completo pede Postgres e Kafka (Docker).
3. O ledger e a reconciliação não têm API HTTP; ficam como exercício (axum).

---

## 9. Aviso

Bancos, contas, pessoas e regras de risco são fictícios e servem para estudo; nada vem de sistemas ou dados de empresas reais. Os formatos de mercado (ISO 20022 camt.053, RFC 9457, W3C Trace Context, Idempotency-Key) seguem as especificações públicas, em subconjunto.

#!/usr/bin/env bash
# Roda as demos e grava as saídas em docs/saidas/, que as páginas mostram.
# Depois: python3 scripts/docs.py --atualizar
#
# As demos em Java rodam com o Maven wrapper (ou com javac/java direto se JAVA_DIRETO=1,
# útil em ambientes sem acesso ao Maven Central).
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p docs/saidas

echo "Go..."
go run ./01-conector-bancario/cmd/demo > docs/saidas/01-conector.txt
go run ./06-receptor-de-webhooks/cmd/demo > docs/saidas/06-webhooks.txt

echo "Rust..."
cargo run -q -p ledger > docs/saidas/05-ledger.txt
cargo run -q -p reconciliacao > docs/saidas/07-reconciliacao.txt

echo "Java..."
java_demo() { # $1 = módulo, $2 = classe principal, $3 = arquivo de saída
  if [[ "${JAVA_DIRETO:-0}" == "1" ]]; then
    local out; out=$(mktemp -d)
    javac -d "$out" $(find "$1/src/main/java" -name '*.java') 2>/dev/null
    java -Dstdout.encoding=UTF-8 -cp "$out" "$2" > "$3"
  else
    ./mvnw -q -pl "$1" compile exec:java -Dexec.mainClass="$2" > "$3"
  fi
}
java_demo 02-risk-engine exemplos.risco.RiskEngineDemo docs/saidas/02-risk.txt
java_demo 03-api-de-pagamentos/nucleo exemplos.pagamentos.PagamentosDemo docs/saidas/03-pagamentos.txt
java_demo 04-saga-de-transferencia/nucleo exemplos.saga.SagaDemo docs/saidas/04-saga.txt

# As saídas não devem ter o caminho temporário da máquina de quem rodou.
sed -i.bak -E 's#/tmp/[^ ]*ledger-demo.eventos#<pasta temporária>/ledger-demo.eventos#; s#/var/folders/[^ ]*ledger-demo.eventos#<pasta temporária>/ledger-demo.eventos#' docs/saidas/05-ledger.txt && rm -f docs/saidas/05-ledger.txt.bak
echo "ok: $(ls docs/saidas | wc -l) saídas em docs/saidas/"

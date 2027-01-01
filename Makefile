# Atalhos. Cada alvo mostra o comando de verdade, para você poder rodar sem make.
.PHONY: demos testes testes-go testes-java testes-rust frameworks docs saidas

demos:
	go run ./01-conector-bancario/cmd/demo
	./mvnw -q -pl 02-risk-engine compile exec:java
	./mvnw -q -pl 03-api-de-pagamentos/nucleo compile exec:java
	./mvnw -q -pl 04-saga-de-transferencia/nucleo compile exec:java
	cargo run -q -p ledger
	go run ./06-receptor-de-webhooks/cmd/demo
	cargo run -q -p reconciliacao

testes: testes-go testes-java testes-rust docs

testes-go:
	go vet ./... && go test -race ./...

testes-java:
	./mvnw -q -B verify

testes-rust:
	cargo test && cargo clippy --all-targets -- -D warnings

# Spring Boot e Temporal (precisam de acesso ao Maven Central)
frameworks:
	./mvnw -B -Pframeworks verify

docs:
	python3 scripts/docs.py

saidas:
	scripts/capturar_saidas.sh && python3 scripts/docs.py --atualizar

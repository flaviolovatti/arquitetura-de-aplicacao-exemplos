#!/usr/bin/env python3
"""Mantém as páginas de docs/ em dia com o código.

As páginas mostram trechos de código marcados nos fontes com

    // <regiao nome>
    ...
    // </regiao nome>

e saídas de demos guardadas em docs/saidas/<id>.txt. Este script copia os trechos e as
saídas para dentro das páginas (--atualizar) ou confere que as cópias continuam iguais
(padrão, usado no CI). Também confere links, navegação e a presença dos diagramas.

    python3 scripts/docs.py              # confere (falha se algo estiver desatualizado)
    python3 scripts/docs.py --atualizar  # reescreve as cópias nas páginas
    scripts/capturar_saidas.sh           # roda as demos e grava docs/saidas/*.txt

Só usa a biblioteca padrão.
"""
import html
import re
import sys
import textwrap
from pathlib import Path

RAIZ = Path(__file__).resolve().parent.parent
DOCS = RAIZ / "docs"
PAGINAS = [
    "index.html", "ponta-a-ponta.html", "00-bancos-simulados.html", "01-conector-bancario.html",
    "02-risk-engine.html", "03-api-de-pagamentos.html", "04-saga-de-transferencia.html",
    "05-ledger.html", "06-receptor-de-webhooks.html", "07-reconciliacao.html",
]
BLOCO = re.compile(r'(<pre class="(codigo|saida)" data-(regiao|saida)="([^"]+)">)(.*?)(</pre>)', re.S)


def regiao(referencia: str) -> str:
    arquivo, nome = referencia.split("#")
    linhas = (RAIZ / arquivo).read_text(encoding="utf-8").splitlines()
    inicio = fim = None
    for i, linha in enumerate(linhas):
        if re.search(rf"//\s*<regiao {re.escape(nome)}>", linha):
            inicio = i + 1
        elif re.search(rf"//\s*</regiao {re.escape(nome)}>", linha):
            fim = i
            break
    if inicio is None or fim is None:
        raise ValueError(f"região '{nome}' não encontrada em {arquivo}")
    return textwrap.dedent("\n".join(linhas[inicio:fim])).strip("\n")


def saida(ident: str) -> str:
    caminho = DOCS / "saidas" / f"{ident}.txt"
    if not caminho.exists():
        raise ValueError(f"saída {ident} não capturada (rode scripts/capturar_saidas.sh)")
    return caminho.read_text(encoding="utf-8").strip("\n")


def esperado(tipo: str, ref: str) -> str:
    texto = regiao(ref) if tipo == "regiao" else saida(ref)
    return html.escape(texto, quote=False)


def processar(atualizar: bool) -> list[str]:
    erros = []
    for nome in PAGINAS:
        caminho = DOCS / nome
        if not caminho.exists():
            erros.append(f"{nome}: página não existe")
            continue
        texto = caminho.read_text(encoding="utf-8")
        novo_texto = texto

        def trocar(m):
            abre, _, tipo, ref, atual, fecha = m.groups()
            try:
                certo = esperado(tipo, ref)
            except (ValueError, OSError) as e:
                erros.append(f"{nome}: {e}")
                return m.group(0)
            if atual != certo and not atualizar:
                erros.append(f"{nome}: cópia desatualizada de {ref} (rode scripts/docs.py --atualizar)")
            return abre + certo + fecha

        novo_texto = BLOCO.sub(trocar, texto)
        if atualizar and novo_texto != texto:
            caminho.write_text(novo_texto, encoding="utf-8")
            print(f"atualizada: {nome}")

        # links relativos
        for href in re.findall(r'href="([^"#:]+)(?:#[^"]*)?"', novo_texto):
            if not (DOCS / href).exists():
                erros.append(f"{nome}: link quebrado para {href}")
        # diagramas
        if nome not in ("index.html",) and novo_texto.count('class="mermaid"') < 2:
            erros.append(f"{nome}: esperava pelo menos 2 diagramas Mermaid")
        if 'nav class="serie"' not in novo_texto:
            erros.append(f"{nome}: falta a navegação da série")

    indice = (DOCS / "index.html").read_text(encoding="utf-8")
    readme = (RAIZ / "README.md").read_text(encoding="utf-8")
    for nome in PAGINAS[1:]:
        if f'href="{nome}"' not in indice:
            erros.append(f"index.html: não aponta para {nome}")
        if f"docs/{nome}" not in readme:
            erros.append(f"README.md: não aponta para docs/{nome}")
    return erros


def main() -> int:
    atualizar = "--atualizar" in sys.argv
    erros = processar(atualizar)
    for e in erros:
        print("ERRO", e)
    if not erros:
        print(f"{len(PAGINAS)} páginas em dia com o código.")
    return 1 if erros else 0


if __name__ == "__main__":
    sys.exit(main())

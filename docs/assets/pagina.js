// Comportamento comum a todas as páginas: navegação da série, diagramas Mermaid, botão de
// copiar código e progresso de estudo (guardado só neste navegador).

export const PAGINAS = [
  ["index.html", "Início"],
  ["ponta-a-ponta.html", "Ponta a ponta"],
  ["00-bancos-simulados.html", "00 Bancos simulados"],
  ["01-conector-bancario.html", "01 Conector"],
  ["02-risk-engine.html", "02 Risk Engine"],
  ["03-api-de-pagamentos.html", "03 Pagamentos"],
  ["04-saga-de-transferencia.html", "04 Saga"],
  ["05-ledger.html", "05 Ledger"],
  ["06-receptor-de-webhooks.html", "06 Webhooks"],
  ["07-reconciliacao.html", "07 Reconciliação"],
];

const atual = location.pathname.split("/").pop() || "index.html";

// Navegação da série
for (const nav of document.querySelectorAll("nav.serie")) {
  for (const [href, nome] of PAGINAS) {
    const a = document.createElement("a");
    a.href = href;
    a.textContent = nome;
    if (href === atual) a.setAttribute("aria-current", "page");
    nav.append(a);
  }
}

// Botão de copiar nos blocos de código
for (const pre of document.querySelectorAll("pre.codigo")) {
  const rotulo = pre.previousElementSibling;
  if (!rotulo || !rotulo.classList.contains("rotulo")) continue;
  const b = document.createElement("button");
  b.type = "button";
  b.textContent = "copiar";
  b.style.cssText = "padding:2px 8px;font-size:.75rem";
  b.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(pre.innerText);
      b.textContent = "copiado";
      setTimeout(() => (b.textContent = "copiar"), 1500);
    } catch {
      b.textContent = "não deu";
    }
  });
  rotulo.append(b);
}

// Progresso: lê e grava no localStorage, sempre protegido (pode não existir ou lançar exceção).
export function lerProgresso() {
  try {
    return JSON.parse(localStorage.getItem("exemplos-progresso") || "{}");
  } catch {
    return {};
  }
}
export function gravarProgresso(p) {
  try {
    localStorage.setItem("exemplos-progresso", JSON.stringify(p));
  } catch {
    /* sem armazenamento: o progresso vale só nesta visita */
  }
}

// Diagramas Mermaid. Carregados do CDN; sem rede, o texto do diagrama continua legível.
const escuro = document.documentElement.dataset.theme
  ? document.documentElement.dataset.theme === "dark"
  : matchMedia("(prefers-color-scheme: dark)").matches;
if (document.querySelector(".mermaid")) {
  try {
    const { default: mermaid } = await import("https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs");
    mermaid.initialize({
      startOnLoad: false,
      theme: escuro ? "dark" : "neutral",
      fontFamily: '"IBM Plex Sans", "Segoe UI", system-ui, sans-serif',
      sequence: { mirrorActors: false, showSequenceNumbers: true },
      flowchart: { curve: "basis" },
    });
    await mermaid.run({ querySelector: ".mermaid" });
  } catch (e) {
    console.warn("Mermaid não carregou; os diagramas aparecem como texto.", e);
  }
}

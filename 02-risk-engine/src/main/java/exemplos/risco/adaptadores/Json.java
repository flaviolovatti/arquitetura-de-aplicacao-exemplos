// Papel no exemplo: tradução entre texto JSON e Map/List/String/Number/Boolean do Java. Http
// usa para ler os corpos das requisições e escrever as respostas; os testes usam para montar
// pedidos. Fica nos adaptadores porque é formato de fio: o domínio nunca vê JSON.
package exemplos.risco.adaptadores;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Leitor e escritor de JSON mínimo, para a Risk Engine rodar só com o JDK.
 *
 * <p>Em produção use Jackson (ou o JSON-B/JSON-P da sua stack): tratam datas, números grandes,
 * Unicode escapado, streaming e mapeamento para records. Este existe para o exemplo não
 * depender de nada e para mostrar que um parser de JSON é uma descida recursiva simples.
 */
public final class Json {
    private final String s; // o texto inteiro
    private int i;          // posição atual da leitura: cada método consome caracteres a partir daqui

    /** Cada leitura cria seu próprio objeto (com sua posição), então o parser não é compartilhado entre threads. */
    private Json(String s) {
        this.s = s;
    }

    /**
     * Lê um texto que precisa ser um objeto JSON. Números inteiros viram {@code Long}, com
     * ponto ou expoente viram {@code Double}. Erro de sintaxe vira {@code IllegalArgumentException}
     * (que a API HTTP responde como 400).
     */
    @SuppressWarnings("unchecked") // a conversão para Map<String, Object> é segura: objeto() só cria esse tipo
    public static Map<String, Object> objeto(String texto) {
        Object v = new Json(texto).valor();
        if (!(v instanceof Map)) throw new IllegalArgumentException("esperava um objeto JSON");
        return (Map<String, Object>) v;
    }

    /** Descida recursiva: olha o primeiro caractere e decide qual tipo de valor vem a seguir. */
    private Object valor() {
        espacos();
        if (i >= s.length()) throw erro("fim inesperado");
        char c = s.charAt(i);
        return switch (c) {
            case '{' -> objeto();
            case '[' -> lista();
            case '"' -> texto();
            case 't' -> literal("true", Boolean.TRUE);
            case 'f' -> literal("false", Boolean.FALSE);
            case 'n' -> literal("null", null);
            default -> numero();
        };
    }

    /** {@code { "chave": valor, ... }}. LinkedHashMap mantém a ordem das chaves como vieram. */
    private Map<String, Object> objeto() {
        Map<String, Object> m = new LinkedHashMap<>();
        i++;
        espacos();
        if (s.charAt(i) == '}') { i++; return m; }
        while (true) {
            espacos();
            String chave = texto();
            espacos();
            esperar(':');
            m.put(chave, valor());
            espacos();
            if (s.charAt(i) == ',') { i++; continue; }
            esperar('}');
            return m;
        }
    }

    /** {@code [ valor, ... ]}. */
    private List<Object> lista() {
        List<Object> l = new ArrayList<>();
        i++;
        espacos();
        if (s.charAt(i) == ']') { i++; return l; }
        while (true) {
            l.add(valor());
            espacos();
            if (s.charAt(i) == ',') { i++; continue; }
            esperar(']');
            return l;
        }
    }

    /**
     * {@code "..."} com os escapes mais comuns. Simplificações: {@code \r}, {@code \b} e
     * {@code \f} viram a própria letra, e os pares substitutos (um emoji escrito como dois escapes
     * Unicode seguidos) não são tratados. Um texto sem aspas de fechamento estoura com
     * {@code StringIndexOutOfBoundsException}, que a API responde como 500, não 400.
     */
    private String texto() {
        esperar('"');
        StringBuilder b = new StringBuilder();
        while (s.charAt(i) != '"') {
            char c = s.charAt(i++);
            if (c == '\\') {
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'u' -> { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    default -> b.append(e); // \" \\ \/ viram o próprio caractere
                }
            } else {
                b.append(c);
            }
        }
        i++;
        return b.toString();
    }

    /** Aceita qualquer sequência de dígitos, sinais, ponto e expoente; quem valida é o parseLong/parseDouble. */
    private Object numero() {
        int inicio = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        String n = s.substring(inicio, i);
        if (n.isEmpty()) throw erro("valor inválido");
        return n.contains(".") || n.contains("e") || n.contains("E") ? (Object) Double.parseDouble(n) : (Object) Long.parseLong(n);
    }

    /** {@code true}, {@code false} ou {@code null}. */
    private Object literal(String palavra, Object v) {
        if (!s.startsWith(palavra, i)) throw erro("esperava " + palavra);
        i += palavra.length();
        return v;
    }

    /** Consome o caractere {@code c} ou falha dizendo a posição. */
    private void esperar(char c) {
        if (i >= s.length() || s.charAt(i) != c) throw erro("esperava '" + c + "'");
        i++;
    }

    /** Pula espaços, tabs e quebras de linha. */
    private void espacos() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    /** Erro com a posição, para o 400 dizer onde o JSON quebrou. */
    private IllegalArgumentException erro(String msg) {
        return new IllegalArgumentException("JSON inválido na posição " + i + ": " + msg);
    }

    /** Escreve Map, List, String, Number, Boolean e null. */
    public static String escrever(Object v) {
        StringBuilder b = new StringBuilder();
        escrever(b, v);
        return b.toString();
    }

    private static void escrever(StringBuilder b, Object v) {
        // switch com padrões sobre Object: "case null" trata o nulo sem NullPointerException,
        // "case String t" testa o tipo e já dá a variável. Aqui precisa de default, porque
        // Object não é selado. Map e List usam <?, ?> e <?> (tipo genérico desconhecido).
        switch (v) {
            case null -> b.append("null");
            case String t -> {
                b.append('"');
                for (char c : t.toCharArray()) {
                    switch (c) {
                        case '"' -> b.append("\\\"");
                        case '\\' -> b.append("\\\\");
                        case '\n' -> b.append("\\n");
                        default -> b.append(c);
                    }
                }
                b.append('"');
            }
            case Number n -> b.append(n);
            case Boolean bo -> b.append(bo);
            case Map<?, ?> m -> {
                b.append('{');
                Iterator<? extends Map.Entry<?, ?>> it = m.entrySet().iterator();
                while (it.hasNext()) {
                    var e = it.next();
                    escrever(b, String.valueOf(e.getKey()));
                    b.append(':');
                    escrever(b, e.getValue());
                    if (it.hasNext()) b.append(',');
                }
                b.append('}');
            }
            case List<?> l -> {
                b.append('[');
                for (int k = 0; k < l.size(); k++) {
                    if (k > 0) b.append(',');
                    escrever(b, l.get(k));
                }
                b.append(']');
            }
            default -> escrever(b, v.toString()); // qualquer outro objeto vira texto (ex.: Instant)
        }
    }
}

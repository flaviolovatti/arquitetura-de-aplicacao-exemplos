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
    private final String s;
    private int i;

    private Json(String s) {
        this.s = s;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> objeto(String texto) {
        Object v = new Json(texto).valor();
        if (!(v instanceof Map)) throw new IllegalArgumentException("esperava um objeto JSON");
        return (Map<String, Object>) v;
    }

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
                    default -> b.append(e);
                }
            } else {
                b.append(c);
            }
        }
        i++;
        return b.toString();
    }

    private Object numero() {
        int inicio = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        String n = s.substring(inicio, i);
        if (n.isEmpty()) throw erro("valor inválido");
        return n.contains(".") || n.contains("e") || n.contains("E") ? (Object) Double.parseDouble(n) : (Object) Long.parseLong(n);
    }

    private Object literal(String palavra, Object v) {
        if (!s.startsWith(palavra, i)) throw erro("esperava " + palavra);
        i += palavra.length();
        return v;
    }

    private void esperar(char c) {
        if (i >= s.length() || s.charAt(i) != c) throw erro("esperava '" + c + "'");
        i++;
    }

    private void espacos() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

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
            default -> escrever(b, v.toString());
        }
    }
}

package exemplos.pagamentos.spring.persistencia;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * Serializa um mapa simples (texto e números) em JSON. Fica à mão, em vez de usar o
 * ObjectMapper do Jackson, para o formato do evento gravado na outbox não depender da versão
 * do Jackson (o Spring Boot 4 trocou o Jackson 2 pelo 3). O contrato do evento é nosso.
 */
public final class ParaJson {
    private ParaJson() {}

    public static String de(Map<String, Object> m) {
        return m.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> texto(e.getKey()) + ":" + valor(e.getValue()))
                .collect(Collectors.joining(",", "{", "}"));
    }

    private static String valor(Object v) {
        if (v == null) return "null";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        return texto(v.toString());
    }

    private static String texto(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}

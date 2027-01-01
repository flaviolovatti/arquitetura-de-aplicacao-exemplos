// Papel no exemplo: transforma os dados do evento em texto JSON, para a coluna dados_json da
// outbox (Jdbc.TabelaOutbox) e para o envelope publicado no Kafka (Integracoes.envelope).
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

    /**
     * O mapa vira um objeto JSON com as chaves em ordem alfabética, para o mesmo evento dar
     * sempre o mesmo texto. Só um nível: valores aninhados viram texto pelo toString.
     */
    public static String de(Map<String, Object> m) {
        return m.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> texto(e.getKey()) + ":" + valor(e.getValue()))
                .collect(Collectors.joining(",", "{", "}"));
    }

    /** Números e booleanos sem aspas; o resto como texto. */
    private static String valor(Object v) {
        if (v == null) return "null";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        return texto(v.toString());
    }

    /**
     * Texto entre aspas, escapando barra e aspas. Não escapa quebras de linha e outros caracteres
     * de controle: basta para os dados deste exemplo, mas uma biblioteca de JSON faria melhor.
     */
    private static String texto(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}

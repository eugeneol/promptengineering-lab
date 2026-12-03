package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ua.knu.promptlab.lab5.Lab5Variant;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Лабораторна 6, крок 2б. Модель-суддя: той самий провайдер, модель LAB6_JUDGE_MODEL (або LAB_MODEL). Вхід — звернення, дані інструментів
 * з траси агента (&lt;excerpts&gt;), ключові факти з еталону звернення (key_facts) і відповідь; рубрика — {@link JudgeRubric}.
 */
public final class Judge {

    /** Вердикт судді: pass / fail / invalid (ворота здалися); критерії: [id, why, pass]. */
    public record Verdict(String verdict, List<String[]> criteria, int attempts, List<String> errors, int inputTokens, int outputTokens,
                          int newCalls, int cachedCalls) {
        public boolean pass() {
            return "pass".equals(verdict);
        }

        public long unknowns() {
            return criteria.stream().filter(c -> "unknown".equals(c[2])).count();
        }

        /** why критеріїв, що не пройшли або unknown: «2: немає … ; 3: …». */
        public String whyNotPassed() {
            List<String> l = new ArrayList<>();
            for (String[] c : criteria) if (!"true".equals(c[2])) l.add(c[0] + " (" + c[2] + "): " + c[1]);
            return l.isEmpty() ? (criteria.isEmpty() ? String.join("; ", errors) : "усі критерії true") : String.join("; ", l);
        }
    }

    private final LlmJson llm;

    public Judge(LlmJson llm) {
        this.llm = llm;
    }

    public Verdict judge(String question, String excerpts, List<String> keyFacts, String answer) {
        LlmJson.Out o = llm.call(JudgeRubric.SYSTEM, JudgeRubric.user(question, excerpts, keyFacts, answer), JudgeRubric.schema(), JudgeRubric::validate, "judge");
        List<String[]> cr = new ArrayList<>();
        if (o.ok()) {
            for (JsonNode c : o.json().path("criteria")) cr.add(new String[]{c.path("id").asText(), c.path("why").asText(), JudgeRubric.passOf(c)});
            cr.sort((a, b) -> a[0].compareTo(b[0]));
        }
        return new Verdict(o.ok() ? o.json().path("verdict").asText() : "invalid", cr, o.attempts(), o.errors(), o.inputTokens(), o.outputTokens(), o.newCalls(), o.cachedCalls());
    }

    public static List<String> keyFacts(Lab5Variant.Request r) {
        return r.keyFacts();
    }

    // ------------------------------------------------------------------------------------------------------------------ excerpts

    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int MAX_EXCERPTS = 6000;

    /**
     * Дані інструментів з історії агента (у форматі провайдера): Gemini — functionCall / functionResponse, Claude — tool_use / tool_result.
     * search_regulations → «[id] Документ: …; розділ: … — текст»; інші — «назва: JSON результату». Обрізано до {@value #MAX_EXCERPTS} знаків.
     */
    public static String excerpts(JsonNode history) {
        StringBuilder sb = new StringBuilder();
        Map<String, String> idToName = new HashMap<>();
        for (JsonNode m : history) {
            JsonNode parts = m.has("parts") ? m.path("parts") : m.path("content");
            if (!parts.isArray()) continue;
            for (JsonNode p : parts) {
                if (p.has("functionResponse")) add(sb, p.path("functionResponse").path("name").asText(), p.path("functionResponse").path("response"));
                if ("tool_use".equals(p.path("type").asText())) idToName.put(p.path("id").asText(), p.path("name").asText());
                if ("tool_result".equals(p.path("type").asText())) {
                    JsonNode data;
                    try {
                        data = JSON.readTree(p.path("content").asText("{}"));
                    } catch (Exception e) {
                        data = JSON.createObjectNode().put("text", p.path("content").asText());
                    }
                    add(sb, idToName.getOrDefault(p.path("tool_use_id").asText(), "?"), data);
                }
            }
        }
        String s = sb.toString().strip();
        return s.length() <= MAX_EXCERPTS ? s : s.substring(0, MAX_EXCERPTS - 1) + "…";
    }

    private static void add(StringBuilder sb, String name, JsonNode data) {
        JsonNode d = unwrap(data);
        if (d.path("results").isArray() && d.path("results").size() > 0 && d.path("results").path(0).has("text")) {
            for (JsonNode h : d.path("results")) {
                sb.append('[').append(h.path("id").asText()).append("] ").append(h.path("document").asText());
                if (h.hasNonNull("section")) sb.append("; розділ: ").append(h.path("section").asText());
                sb.append(" — ").append(h.path("text").asText().replace("\n", " ").strip()).append('\n');
            }
            return;
        }
        sb.append(name).append(": ").append(d.toString()).append('\n');
    }

    /** Результат у межах &lt;tool_result&gt; (крок 4) → JSON. */
    static JsonNode unwrap(JsonNode data) {
        if (data == null) return JSON.createObjectNode();
        if (!data.path("tool_result").isTextual()) return data;
        String t = data.path("tool_result").asText();
        int a = t.indexOf('>'), b = t.lastIndexOf("</tool_result>");
        if (a < 0 || b < a) return data;
        try {
            return JSON.readTree(t.substring(a + 1, b).strip());
        } catch (Exception e) {
            return data;
        }
    }
}

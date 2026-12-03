package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Лабораторна 6, крок 3. Оптимізатор — модель з метапромптом (слайд «Оптимізація промпту» лекції 6): отримує поточний системний промпт агента
 * і 2–4 провали кроку 1 (звернення, відповідь агента, інструменти, що не пройшло за перевіркою коду) і повертає нову версію промпту з
 * поясненням кожної зміни. Еталонні ключові факти й правильні аргументи оптимізатор НЕ бачить (лапки «…» у причинах замінено на «…»),
 * щоб він не «злив» відповіді в промпт. Рішення, чи прийняти новий промпт, ухвалює eval, а не оптимізатор.
 */
public final class Optimizer {

    public static final int MAX_ERRORS = 4;
    public static final int MAX_PROMPT = 8000;

    public static final String METAPROMPT = """
            Ти — інженер промптів. Тобі дають системний промпт бота підтримки студентів університету (агент з інструментами) у <prompt> \
            і звернення, де бот помилився, у <errors>: текст звернення, відповідь бота, які інструменти він викликав і що не пройшло за \
            перевіркою коду.
            Запропонуй нову версію системного промпту, яка виправляє ці помилки й не ламає решту. Зберігай мову, дані сесії й усі правила, \
            які не стосуються помилок. Поясни кожну зміну в changes (what — що змінено, why — яку помилку це виправляє).
            Поверни JSON за схемою: changes і system_prompt — ПОВНИЙ текст нового промпту.""";

    /** Один провал для метапромпту. */
    public record Failure(String id, String question, String answer, String tools, List<String> failed) {
    }

    /** Результат: зміни [what, why], новий промпт (null — ворота здалися), спроби, токени, виклики. */
    public record Result(List<String[]> changes, String systemPrompt, LlmJson.Out out) {
        public boolean ok() {
            return systemPrompt != null;
        }
    }

    private final LlmJson llm;

    public Optimizer(LlmJson llm) {
        this.llm = llm;
    }

    /** Причини без еталонних значень: «у відповіді немає ключового факту «двох разів»» → «… «…»». */
    public static String sanitize(String failed) {
        return failed.replaceAll("«[^»]*»", "«…»").replaceAll("(«…»)( / «…»| або «…»)+", "$1");
    }

    public static String user(String prompt, List<Failure> failures) {
        StringBuilder sb = new StringBuilder("<prompt>\n").append(prompt).append("\n</prompt>\n<errors>\n");
        for (Failure f : failures) {
            sb.append("<error>\n<question>").append(f.question()).append("</question>\n<answer>").append(f.answer()).append("</answer>\n<tools>")
                    .append(f.tools()).append("</tools>\n<failed>");
            List<String> s = new ArrayList<>();
            for (String x : f.failed()) s.add(sanitize(x));
            sb.append(String.join("; ", s)).append("</failed>\n</error>\n");
        }
        return sb.append("</errors>").toString();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    public static JsonNode schema() {
        ObjectNode s = JSON.createObjectNode();
        s.put("type", "object");
        ObjectNode p = s.putObject("properties");
        ObjectNode ch = p.putObject("changes");
        ch.put("type", "array").put("description", "Кожна зміна промпту окремо");
        ObjectNode it = ch.putObject("items");
        it.put("type", "object");
        it.putObject("properties").putObject("what").put("type", "string").put("description", "Що змінено");
        ((ObjectNode) it.path("properties")).putObject("why").put("type", "string").put("description", "Яку помилку це виправляє");
        it.putArray("required").add("what").add("why");
        it.put("additionalProperties", false);
        p.putObject("system_prompt").put("type", "string").put("description", "Повний текст нового системного промпту");
        s.putArray("required").add("changes").add("system_prompt");
        s.put("additionalProperties", false);
        return s;
    }

    public static String validate(JsonNode n) {
        if (n == null || !n.isObject()) return "відповідь не є JSON-об'єктом за схемою";
        if (!n.path("changes").isArray() || n.path("changes").isEmpty()) return "changes має бути непорожнім масивом";
        String sp = n.path("system_prompt").asText("").strip();
        if (sp.length() < 200) return "system_prompt має бути ПОВНИМ текстом промпту (зараз " + sp.length() + " знаків)";
        if (sp.length() > MAX_PROMPT) return "system_prompt задовгий (" + sp.length() + " знаків, межа " + MAX_PROMPT + ")";
        return null;
    }

    public Result optimize(String prompt, List<Failure> failures) {
        LlmJson.Out o = llm.call(METAPROMPT, user(prompt, failures), schema(), Optimizer::validate, "optimizer");
        List<String[]> ch = new ArrayList<>();
        if (o.ok()) for (JsonNode c : o.json().path("changes")) ch.add(new String[]{c.path("what").asText(), c.path("why").asText()});
        return new Result(ch, o.ok() ? o.json().path("system_prompt").asText().strip() : null, o);
    }
}

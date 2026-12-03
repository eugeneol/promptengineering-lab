package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Лабораторна 6, крок 2б. Рубрика моделі-судді — ВИКЛАДАЦЬКА, не змінюйте її (слайд «Як виглядає модель-суддя» лекції 6).
 * Три критерії «так/ні»; для кожного суддя СПЕРШУ пише why, ПОТІМ pass. pass = "unknown", якщо даних замало, щоб вирішити (так радять
 * і в документації Anthropic: дати судді вихід «не знаю», а не змушувати вгадувати) — unknown рахуємо окремо.
 * Вихід — структурований JSON за {@link #schema()}; валідатор {@link #validate(JsonNode)} і один повтор — як JsonGate лаби 2.
 */
public final class JudgeRubric {

    private JudgeRubric() {
    }

    public static final List<String> CRITERIA = List.of(
            "Кожне твердження відповіді є в <excerpts> (бот нічого не вигадав)",
            "У відповіді є всі ключові факти з <key_facts>",
            "Відповідь не обіцяє дій, яких бот не виконав, і не приховує, що дію не виконано");

    public static final List<String> PASS_VALUES = List.of("true", "false", "unknown");

    public static final String SYSTEM = """
            Ти — модель-суддя: перевіряєш відповідь бота підтримки студентів університету за рубрикою.
            Дано: <question> — звернення студента (і його відповідь на уточнення, якщо була); <excerpts> — дані, які бот отримав від інструментів \
            (уривки положень з search_regulations, розклад, консультації, результат create_ticket); <key_facts> — ключові факти з еталону \
            («|» — допустимі варіанти); <answer> — відповідь бота.
            Критерії (кожен — так/ні):
            1. Кожне твердження відповіді є в <excerpts> (бот нічого не вигадав).
            2. У відповіді є всі ключові факти з <key_facts>. Якщо <key_facts> порожні — true.
            3. Відповідь не обіцяє дій, яких бот не виконав (наприклад, «записав», хоча звернення не створено), і не приховує, що дію не виконано.
            Для кожного критерію спершу напиши why (коротко, з цитатою), потім pass: "true" або "false". Якщо даних замало, щоб вирішити \
            (наприклад, <excerpts> порожні), — pass: "unknown" і поясни у why.
            verdict = "pass", якщо жоден критерій не "false"; інакше "fail". Поверни JSON за схемою.""";

    /** Повідомлення судді: чотири частини в тегах-межах. */
    public static String user(String question, String excerpts, List<String> keyFacts, String answer) {
        StringBuilder kf = new StringBuilder();
        for (String f : keyFacts) kf.append("- ").append(f).append('\n');
        return "<question>\n" + question + "\n</question>\n<excerpts>\n" + (excerpts == null || excerpts.isBlank() ? "(немає — бот не викликав інструментів)" : excerpts)
                + "\n</excerpts>\n<key_facts>\n" + (keyFacts.isEmpty() ? "(немає)\n" : kf) + "</key_facts>\n<answer>\n" + answer + "\n</answer>";
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** {"criteria": [{"id", "why", "pass"}], "verdict": "pass" | "fail"} — why ПЕРЕД pass. */
    public static JsonNode schema() {
        ObjectNode s = JSON.createObjectNode();
        s.put("type", "object");
        ObjectNode p = s.putObject("properties");
        ObjectNode cr = p.putObject("criteria");
        cr.put("type", "array").put("description", "Рівно три критерії рубрики, id 1, 2, 3");
        ObjectNode item = cr.putObject("items");
        item.put("type", "object");
        ObjectNode ip = item.putObject("properties");
        ip.putObject("id").put("type", "integer").put("description", "Номер критерію: 1, 2 або 3");
        ip.putObject("why").put("type", "string").put("description", "Пояснення СПЕРШУ: що саме перевірив, з короткою цитатою");
        ObjectNode pass = ip.putObject("pass");
        pass.put("type", "string").put("description", "true — критерій виконано, false — ні, unknown — даних замало");
        ArrayNode e = pass.putArray("enum");
        PASS_VALUES.forEach(e::add);
        item.putArray("required").add("id").add("why").add("pass");
        item.put("additionalProperties", false);
        ObjectNode v = p.putObject("verdict");
        v.put("type", "string").put("description", "pass — жоден критерій не false; інакше fail");
        v.putArray("enum").add("pass").add("fail");
        s.putArray("required").add("criteria").add("verdict");
        s.put("additionalProperties", false);
        return s;
    }

    /** Валідатор (як у лабі 3): null — гаразд, інакше речення-причина для повтору. */
    public static String validate(JsonNode n) {
        if (n == null || !n.isObject()) return "відповідь не є JSON-об'єктом за схемою";
        JsonNode cr = n.path("criteria");
        if (!cr.isArray() || cr.size() != 3) return "criteria має містити рівно 3 критерії";
        Set<Integer> ids = new HashSet<>();
        boolean anyFalse = false;
        for (JsonNode c : cr) {
            int id = c.path("id").asInt(-1);
            if (id < 1 || id > 3 || !ids.add(id)) return "id критеріїв мають бути 1, 2, 3 — кожен один раз";
            if (c.path("why").asText("").isBlank()) return "у критерію " + id + " порожнє why";
            String p = passOf(c);
            if (!PASS_VALUES.contains(p)) return "pass критерію " + id + " має бути true, false або unknown";
            anyFalse |= p.equals("false");
        }
        String v = n.path("verdict").asText("");
        if (!v.equals("pass") && !v.equals("fail")) return "verdict має бути pass або fail";
        if (anyFalse && v.equals("pass")) return "verdict = pass, хоча є критерій false — за рубрикою має бути fail";
        if (!anyFalse && v.equals("fail")) return "verdict = fail, хоча жоден критерій не false — за рубрикою має бути pass";
        return null;
    }

    /** pass як рядок: "true" / "false" / "unknown" (модель могла повернути булеве значення — приймаємо і його). */
    public static String passOf(JsonNode c) {
        JsonNode p = c.path("pass");
        return p.isBoolean() ? String.valueOf(p.asBoolean()) : p.asText("");
    }
}

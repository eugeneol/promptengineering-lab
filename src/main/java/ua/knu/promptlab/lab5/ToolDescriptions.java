package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.ToolSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Лабораторна 5. Базові описи шести інструментів (слайд 6) — те, що бачить модель: назва, опис і JSON-схема параметрів (як у лабі 3,
 * enum — де можна). Описи навмисно короткі й «середні»: відповідають на питання «що робить», але не завжди — «коли викликати» і «що
 * робити з незвичною відповіддю» (слайд 7). У кроці 3 ви переписуєте опис ОДНОГО інструмента у {@link MyToolDescriptions}.
 * Цей файл не змінюйте.
 */
public final class ToolDescriptions {

    private ToolDescriptions() {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Базові описи: назва → опис. */
    public static final Map<String, String> BASE = new LinkedHashMap<>();

    static {
        BASE.put(Tools.SEARCH, "Пошук у положеннях університету (гібридний пошук лаби 4). Повертає 5 шматків: id, назву положення, розділ і текст.");
        BASE.put(Tools.RETAKES, "Дати перездач предмета: дата, час, аудиторія і номер талона (2 — перездача викладачеві, 3 — комісії).");
        BASE.put(Tools.SCHEDULE, "Розклад пар групи на тиждень: день, час, предмет, вид заняття, викладач, аудиторія, примітка.");
        BASE.put(Tools.CONSULTATIONS, "Консультації викладача: дата, час, аудиторія.");
        BASE.put(Tools.DEBTS, "Академічні борги поточного студента: предмет, вид контролю, наступний талон. Номер студента підставляє програма.");
        BASE.put(Tools.CREATE_TICKET, "Створює звернення в системі університету, наприклад запис на консультацію. Змінює дані: перед створенням "
                + "програма покаже студенту, що буде створено, і спитає підтвердження.");
    }

    /** JSON-схема параметрів інструмента (однакова для базового і вашого опису: змінюється лише description). */
    public static JsonNode parameters(String tool) {
        ObjectNode s = JSON.createObjectNode();
        s.put("type", "object");
        ObjectNode p = s.putObject("properties");
        ArrayNode req = JSON.createArrayNode();
        switch (tool) {
            case Tools.SEARCH -> {
                str(p, "query", "Пошуковий запит: кілька ключових слів мовою положень, наприклад «повторне вивчення дисципліни»");
                req.add("query");
            }
            case Tools.RETAKES -> {
                str(p, "subject", "Назва предмета, наприклад «Бази даних»");
                req.add("subject");
            }
            case Tools.SCHEDULE -> {
                str(p, "group", "Шифр групи у форматі КН-21: 2–4 великі літери, дефіс, дві цифри");
                req.add("group");
            }
            case Tools.CONSULTATIONS -> {
                str(p, "teacher", "Прізвище викладача, наприклад «Коваль»");
                req.add("teacher");
            }
            case Tools.DEBTS -> {
                // без параметрів: номер студента підставляє код (слайди 6 і 17)
            }
            case Tools.CREATE_TICKET -> {
                ObjectNode kind = str(p, "kind", "Вид звернення: consultation — запис на консультацію, retake — запис на перездачу, other — інше");
                ArrayNode e = kind.putArray("enum");
                Tools.TICKET_KINDS.forEach(e::add);
                str(p, "subject", "Предмет");
                str(p, "teacher", "Викладач (прізвище та ініціали, як у даних консультацій)");
                str(p, "date", "Дата у форматі YYYY-MM-DD, наприклад 2026-12-05");
                str(p, "time", "Час у форматі HH:MM, наприклад 14:00");
                str(p, "room", "Аудиторія");
                str(p, "text", "Короткий текст звернення від імені студента");
                req.add("kind").add("subject").add("text");
            }
            default -> throw new IllegalArgumentException("невідомий інструмент " + tool);
        }
        s.set("required", req);
        return s;
    }

    private static ObjectNode str(ObjectNode props, String name, String description) {
        ObjectNode o = props.putObject(name);
        o.put("type", "string").put("description", description);
        return o;
    }

    /**
     * Описи для моделі: базові, а для інструмента {@code overrideTool} — опис {@code overrideDescription} (крок 3). Бонусний інструмент
     * (якщо ввімкнено) додається в кінець.
     */
    public static List<ToolSpec> specs(String overrideTool, String overrideDescription, ToolSpec bonus) {
        List<ToolSpec> out = new ArrayList<>();
        for (Map.Entry<String, String> e : BASE.entrySet()) {
            String d = e.getKey().equals(overrideTool) && overrideDescription != null && !overrideDescription.isBlank()
                    ? overrideDescription.strip() : e.getValue();
            out.add(new ToolSpec(e.getKey(), d, parameters(e.getKey())));
        }
        if (bonus != null) out.add(bonus);
        return out;
    }

    public static List<ToolSpec> base() {
        return specs(null, null, null);
    }

    /**
     * Перевірка вашого опису з {@link MyToolDescriptions}: null — усе гаразд (або нічого не змінено), інакше — речення, що не так.
     */
    public static String checkMine(String tool, String description) {
        boolean noTool = tool == null || tool.isBlank();
        boolean noDesc = description == null || description.isBlank();
        if (noTool && noDesc) return null;
        if (noTool) return "у MyToolDescriptions.DESCRIPTION є текст, але TOOL порожній — впишіть назву інструмента, наприклад \"get_consultations\"";
        if (!BASE.containsKey(tool.strip())) return "MyToolDescriptions.TOOL = \"" + tool + "\" — такого інструмента немає; допустимо: " + String.join(", ", BASE.keySet());
        if (noDesc) return "MyToolDescriptions.DESCRIPTION порожній — впишіть новий опис інструмента " + tool;
        if (description.strip().equals(BASE.get(tool.strip()))) return "новий опис збігається з базовим — змініть текст";
        if (description.strip().length() > 1024) return "опис довший за 1024 знаки — скоротіть (Claude і Gemini радять стислі описи)";
        return null;
    }

    /** Чи заповнено MyToolDescriptions (TOOL і DESCRIPTION) без помилок. */
    public static boolean hasMine() {
        return MyToolDescriptions.TOOL != null && !MyToolDescriptions.TOOL.isBlank() && checkMine(MyToolDescriptions.TOOL, MyToolDescriptions.DESCRIPTION) == null;
    }

    /** Приклад «добре» зі слайда 7 — лише для MOCK, коли ваш файл ще порожній (щоб крок 3 було видно без ключа). */
    public static final String MOCK_EXAMPLE_TOOL = Tools.CONSULTATIONS;
    public static final String MOCK_EXAMPLE = "Консультації одного викладача: дата, час, аудиторія. Викликай, коли студент хоче консультацію. "
            + "Якщо прийшло кілька викладачів — перепитай студента, кого саме він має на увазі, і не обирай сам.";

    /** Приклади з матеріалів курсу (слайд 7 «ДОБРЕ», пакет вхідних даних, MOCK) — копія не заборонена, але це не ваш опис. */
    public static final List<String> EXAMPLES = List.of(
            "Консультації одного викладача: дата, час, аудиторія. Викликай, коли студент хоче консультацію. Якщо прийшло кілька викладачів — перепитай студента.",
            MOCK_EXAMPLE);

    /** Чи збігається опис дослівно (після нормалізації пробілів) з прикладом зі слайда 7 / пакета вхідних даних. */
    public static boolean isExample(String description) {
        String d = ws(description);
        return !d.isEmpty() && EXAMPLES.stream().anyMatch(e -> ws(e).equals(d));
    }

    private static String ws(String s) {
        return s == null ? "" : s.replace('\u00a0', ' ').replaceAll("\\s+", " ").strip();
    }
}

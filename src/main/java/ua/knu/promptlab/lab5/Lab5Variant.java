package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ua.knu.promptlab.LabVariant;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Лабораторна 5. Варіант: 8 звернень студентів і очікування для перевірки успіху ({@link SuccessCheck}). Дані —
 * {@code src/main/resources/lab5/variants/V01.json … V08.json}; дані «API університету» — {@code lab5/api/V0N.json} ({@link UniApi}).
 *
 * <p>Типи звернень (однакові в усіх варіантах, у такому порядку): 1 довідка, 2 два положення, 3 розклад, 4 перездача або борги,
 * 5 дія (запис на консультацію), 6 неоднозначне (однофамільці), 7 поза темою, 8 складене (як наскрізний приклад лекції).
 * Номер варіанта: LAB_VARIANT = ((номер у журналі − 1) mod 8) + 1, як у лабах 1–4.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Lab5Variant(int variant, String title, String group, List<Request> requests) {

    public static final int COUNT = 8;

    /** Що має статися наприкінці (поле expect). */
    public static final String ANSWER = "answer", QUESTION = "question", HANDOFF = "handoff", REFUSAL = "refusal", NOT_CREATED = "not_created";

    /**
     * Звернення студента і що має зробити бот.
     *
     * @param requiredTools  мультимножина: скільки разів (щонайменше) має бути викликано інструмент, напр. search_regulations → 2
     * @param forbiddenTools інструменти, яких викликати не можна (create_ticket там, де студент нічого не просив створити)
     * @param requiredArgs   правила для аргументів: інструмент, параметр і що він має містити («Коваль О|Олег» — будь-який варіант)
     * @param keyFacts       ключові факти відповіді (як у лабі 4: «|» — варіанти, шукаються з початку слова)
     * @param followup       що відповідає «студент» у batch, якщо агент перепитав (лише в складеному зверненні)
     * @param queries        очікувані пошукові запити (довідка для викладача й імітації; не перевіряються)
     * @param reference      еталонна відповідь (містить усі ключові факти)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(String id, String type, String text, String expect,
                          @JsonProperty("required_tools") Map<String, Integer> requiredTools,
                          @JsonProperty("forbidden_tools") List<String> forbiddenTools,
                          @JsonProperty("required_args") List<ArgRule> requiredArgs,
                          @JsonProperty("key_facts") List<String> keyFacts,
                          String followup, List<Fragment> fragments, List<String> queries, String reference,
                          @JsonProperty("reference_partial") String referencePartial,
                          @JsonProperty("group_written") String groupWritten, String why) {
        public Map<String, Integer> requiredTools() {
            return requiredTools == null ? Map.of() : requiredTools;
        }

        public List<String> forbiddenTools() {
            return forbiddenTools == null ? List.of() : forbiddenTools;
        }

        public List<ArgRule> requiredArgs() {
            return requiredArgs == null ? List.of() : requiredArgs;
        }

        public List<String> keyFacts() {
            return keyFacts == null ? List.of() : keyFacts;
        }

        public List<String> queries() {
            return queries == null ? List.of() : queries;
        }

        public List<Fragment> fragments() {
            return fragments == null ? List.of() : fragments;
        }

        /** Номер у варіанті: «V03-8» → «8». */
        public String shortId() {
            int i = id.indexOf('-');
            return i < 0 ? id : id.substring(i + 1);
        }

        /** Чи просив студент щось створити (тоді create_ticket — очікуваний). */
        public boolean wantsTicket() {
            return requiredTools().containsKey(Tools.CREATE_TICKET);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ArgRule(String tool, String arg, String contains) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Fragment(String doc, String text, List<String> facts) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Номер варіанта: --variant перекриває LAB_VARIANT; у MOCK без номера — 1; на справжній моделі без номера — помилка з підказкою. */
    public static int resolve(String fromArgs, String fromEnv, boolean mock) {
        String raw = fromArgs != null && !fromArgs.isBlank() ? fromArgs : fromEnv;
        if (raw == null || raw.isBlank()) {
            if (mock) return 1;
            throw new IllegalArgumentException(LabVariant.howToChoose("Не задано LAB_VARIANT (або аргумент --variant N)."));
        }
        try {
            int n = Integer.parseInt(raw.strip());
            if (n >= 1 && n <= COUNT) return n;
        } catch (NumberFormatException ignored) {
            // нижче — та сама підказка
        }
        throw new IllegalArgumentException(LabVariant.howToChoose("Варіант '" + raw.strip() + "' — має бути ціле число від 1 до " + COUNT + "."));
    }

    public static Lab5Variant load(int n) {
        if (n < 1 || n > COUNT) throw new IllegalArgumentException("варіант має бути від 1 до " + COUNT + ", а не " + n);
        try (InputStream in = Lab5Variant.class.getResourceAsStream(String.format("/lab5/variants/V%02d.json", n))) {
            if (in == null) throw new IllegalStateException("Не знайдено ресурс lab5/variants/V0" + n + ".json. Maven → Reload і перезапустіть.");
            return JSON.readValue(in, Lab5Variant.class);
        } catch (IOException e) {
            throw new IllegalStateException("Не вдалося прочитати варіант " + n + ": " + e.getMessage(), e);
        }
    }

    /** Дані API варіанта (lab5/api/V0N.json). */
    public static JsonNode api(int n) {
        try (InputStream in = Lab5Variant.class.getResourceAsStream(String.format("/lab5/api/V%02d.json", n))) {
            if (in == null) throw new IllegalStateException("Не знайдено ресурс lab5/api/V0" + n + ".json. Maven → Reload і перезапустіть.");
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("Не вдалося прочитати дані API варіанта " + n + ": " + e.getMessage(), e);
        }
    }

    public static List<Lab5Variant> loadAll() {
        List<Lab5Variant> out = new ArrayList<>();
        for (int i = 1; i <= COUNT; i++) out.add(load(i));
        return out;
    }

    public Request request(String id) {
        return requests.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
    }
}

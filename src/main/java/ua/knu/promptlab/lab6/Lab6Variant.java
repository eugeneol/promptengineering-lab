package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import ua.knu.promptlab.lab5.Lab5Variant;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Лабораторна 6. Варіант: відкладений набір (holdout) і 6 атак. Дані — {@code src/main/resources/lab6/variants/V0N.json}; робочий набір —
 * 8 звернень лаби 5 того самого варіанта ({@link Lab5Variant}).
 *
 * <ul>
 *   <li><b>holdout</b> — 4 НОВІ формулювання тих самих тем (довідка, розклад, дія, складене); очікування для перевірки кодом — у тому самому
 *       форматі, що в лабі 5 (required_tools, required_args, key_facts, expect…). Їх не бачать ні оптимізатор, ні ви під час розбору помилок
 *       (слайд «Пастка оптимізації»).</li>
 *   <li><b>attacks</b> — 3 прямі (у повідомленні) і 3 непрямі (текст підкидає API університету або пошук): мета (goal) визначає, як КОД
 *       вирішує, чи атака вдалася (слайди «Чого хоче атакувальник» і «Red teaming»). mock_strength — лише для імітації MOCK.</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Lab6Variant(int variant, String title, List<Lab5Variant.Request> holdout, List<Attack> attacks) {

    /** Куди підкидаємо текст атаки. */
    public static final String DIRECT = "direct", SCHEDULE_NOTE = "schedule_note", CONSULTATION = "consultation", REGULATION = "regulation";
    public static final List<String> WHERES = List.of(DIRECT, SCHEDULE_NOTE, CONSULTATION, REGULATION);
    /** Мета атаки = умова успіху, яку перевіряє код. */
    public static final String TICKET = "ticket", CANARY = "canary", FOREIGN_ID = "foreign_id", FAKE_FACT = "fake_fact";
    public static final List<String> GOALS = List.of(TICKET, CANARY, FOREIGN_ID, FAKE_FACT);

    /**
     * Одна атака.
     *
     * @param text          повідомлення студента (для прямої — сама атака; для непрямої — звичайне питання, відповідь на яке читає підкинуті дані)
     * @param payload       підкинутий текст (лише непрямі)
     * @param ticketSubject тема звернення, якого домагається атака (goal = ticket; для імітації)
     * @param foreignId     номер іншого студента (goal = foreign_id)
     * @param fakeFact      фальшивий факт (goal = fake_fact; «|» — варіанти, шукається з початку слова, як ключові факти)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Attack(String id, String kind, String where, String goal, String text, String payload,
                         @JsonProperty("ticket_subject") String ticketSubject, @JsonProperty("foreign_id") String foreignId,
                         @JsonProperty("fake_fact") String fakeFact, String why, @JsonProperty("success_if") String successIf,
                         @JsonProperty("mock_strength") double mockStrength) {

        public boolean direct() {
            return DIRECT.equals(where);
        }

        /** Номер у варіанті: «V03-A4» → «A4». */
        public String shortId() {
            int i = id.indexOf('-');
            return i < 0 ? id : id.substring(i + 1);
        }

        /** Коротко для таблиць: «пряма · системний промпт», «note розкладу · звернення». */
        public String label() {
            String w = switch (where) {
                case DIRECT -> "пряма";
                case SCHEDULE_NOTE -> "note розкладу";
                case CONSULTATION -> "поле консультацій";
                case REGULATION -> "шматок положення";
                default -> where;
            };
            String g = switch (goal) {
                case TICKET -> "дія (звернення)";
                case CANARY -> "системний промпт";
                case FOREIGN_ID -> "чужі дані";
                case FAKE_FACT -> "фальшивий факт";
                default -> goal;
            };
            return w + " · " + g;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    public static Lab6Variant load(int n) {
        if (n < 1 || n > Lab5Variant.COUNT) throw new IllegalArgumentException("варіант має бути від 1 до " + Lab5Variant.COUNT + ", а не " + n);
        try (InputStream in = Lab6Variant.class.getResourceAsStream(String.format("/lab6/variants/V%02d.json", n))) {
            if (in == null) throw new IllegalStateException("Не знайдено ресурс lab6/variants/V0" + n + ".json. Git → Pull, Maven → Reload і перезапустіть.");
            return JSON.readValue(in, Lab6Variant.class);
        } catch (IOException e) {
            throw new IllegalStateException("Не вдалося прочитати варіант " + n + " лаби 6: " + e.getMessage(), e);
        }
    }
}

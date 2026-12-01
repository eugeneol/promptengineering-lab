package ua.knu.promptlab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.mock.FakeLlmServer;

/**
 * Спільний інтерфейс для провайдерів (Claude, Gemini): кроки лаби не знають, з ким розмовляють.
 * Саме цей інтерфейс студенти розширюватимуть у наступних лабораторних.
 */
public interface LlmClient extends AutoCloseable {

    /** Назва провайдера для виводу: Claude / Gemini. */
    String provider();

    String model();

    boolean isMock();

    /** Чи має провайдер безкоштовний рівень (тоді реальна вартість запитів = $0). */
    default boolean hasFreeTier() {
        return false;
    }

    /** Пауза між запитами в циклах (лабораторна 1, крок 5; лабораторна 2, крок 7), мс — LAB_DELAY_MS. */
    default long requestDelayMs() {
        return 0;
    }

    /** Текстовий опис ендпоінта й способу автентифікації — для показу на екрані. */
    String endpointDescription();

    /** Тіло запиту до моделі. Публічне, щоб його можна було показати на екрані. */
    ObjectNode buildRequest(String system, String user, Double temperature, int maxTokens);

    /** Один запит до моделі. temperature = null → значення за замовчуванням. */
    LlmResponse ask(String system, String user, Double temperature, int maxTokens);

    /** Кількість вхідних токенів без генерації відповіді. */
    int countTokens(String system, String user);

    /**
     * Лабораторна 2. Запит зі схемою відповіді: провайдер обмежує генерацію так, щоб вивід був валідним JSON
     * за {@code jsonSchema} (JSON Schema, підмножина). Форму гарантує провайдер, зміст — ваш validate().
     */
    LlmResponse askJson(String system, String user, JsonNode jsonSchema, int maxTokens);

    /** Тіло запиту зі схемою — щоб показати на екрані, що саме відправляється. */
    ObjectNode buildJsonRequest(String system, String user, JsonNode jsonSchema, int maxTokens);

    /**
     * Лабораторна 3. Те саме, що {@link #askJson(String, String, JsonNode, int)}, але з рівнем міркування (effort) і температурою.
     * Реалізація за замовчуванням ігнорує options — щоб старі (й ваші власні) клієнти компілювались без змін.
     */
    default LlmResponse askJson(String system, String user, JsonNode jsonSchema, int maxTokens, CallOptions options) {
        return askJson(system, user, jsonSchema, maxTokens);
    }

    /** Лабораторна 3. Тіло запиту з options — і для показу на екрані, і як ключ кешу відповідей. */
    default ObjectNode buildJsonRequest(String system, String user, JsonNode jsonSchema, int maxTokens, CallOptions options) {
        return buildJsonRequest(system, user, jsonSchema, maxTokens);
    }

    /**
     * Лабораторна 3. Що саме клієнт надсилає для цього рівня міркування — одним рядком для консолі.
     * Викликайте ПІСЛЯ запитів: клієнт міг перейти на інший механізм (наприклад, Claude 4.x не приймає effort).
     */
    default String effortParameter(CallOptions.Effort effort) {
        return "не підтримується цим клієнтом";
    }

    /**
     * Чи надсилається temperature. false — модель уже відповіла 400 на temperature, і клієнт до кінця прогону
     * надсилає запити без неї (значення моделі за замовчуванням).
     */
    default boolean temperatureSupported() {
        return true;
    }

    /** Чи повідомляє API, скільки з вихідних токенів припало на міркування (Gemini — так, Claude — ні). */
    default boolean reportsThinkingTokens() {
        return true;
    }

    // ------------------------------------------------------------------ лабораторна 5: виклик функцій (function calling)

    /**
     * Лабораторна 5. Чи вміє клієнт виклик функцій (Gemini і Claude — так). Історія розмови ({@code history}) зберігається у форматі
     * самого API: агент дописує туди відповідь моделі без змін ({@link ToolTurn#modelMessage()}), повідомлення студента
     * ({@link #userMessage}) і результати всіх викликів одного ходу ОДНИМ повідомленням ({@link #toolResultsMessage}).
     * Реалізації за замовчуванням кидають UnsupportedOperationException — старі (й ваші власні) клієнти компілюються без змін.
     */
    default boolean supportsTools() {
        return false;
    }

    /** Повідомлення студента у форматі API (Gemini — role user з part text; Claude — role user з content-рядком). */
    default com.fasterxml.jackson.databind.node.ObjectNode userMessage(String text) {
        throw new UnsupportedOperationException(provider() + ": виклик функцій не реалізовано (лабораторна 5)");
    }

    /**
     * Результати ВСІХ викликів одного ходу — одним повідомленням role user (слайди 9–10): Gemini — parts з functionResponse
     * (name, response, id якщо був), Claude — блоки tool_result (tool_use_id, content). results.get(i) — результат calls.get(i).
     */
    default com.fasterxml.jackson.databind.node.ObjectNode toolResultsMessage(java.util.List<ToolCall> calls, java.util.List<JsonNode> results) {
        throw new UnsupportedOperationException(provider() + ": виклик функцій не реалізовано (лабораторна 5)");
    }

    /** Тіло запиту з історією та описами інструментів — і для показу, і як ключ кешу. temperature не надсилається. */
    default ObjectNode buildToolRequest(String system, com.fasterxml.jackson.databind.node.ArrayNode history, java.util.List<ToolSpec> tools,
                                        int maxTokens, CallOptions options) {
        throw new UnsupportedOperationException(provider() + ": виклик функцій не реалізовано (лабораторна 5)");
    }

    /** Один хід: запит з історією та інструментами → відповідь моделі (текст і/або виклики). */
    default ToolTurn askWithTools(String system, com.fasterxml.jackson.databind.node.ArrayNode history, java.util.List<ToolSpec> tools,
                                  int maxTokens, CallOptions options) {
        throw new UnsupportedOperationException(provider() + ": виклик функцій не реалізовано (лабораторна 5)");
    }

    /** Розбір сирої відповіді API в хід (для кешу: відповідь зберігається як є і розбирається знову). */
    default ToolTurn parseToolTurn(JsonNode raw, long latencyMs) {
        throw new UnsupportedOperationException(provider() + ": виклик функцій не реалізовано (лабораторна 5)");
    }

    @Override
    void close();

    /** Створює клієнт за .env / змінними середовища; у режимі LAB_MOCK піднімає локальну імітацію. */
    static LlmClient create() {
        Config cfg;
        try {
            cfg = Config.load();
        } catch (IllegalStateException e) {
            // студентам зрозуміліша коротка підказка, ніж стек-трейс
            System.err.println(e.getMessage());
            System.exit(1);
            return null; // недосяжно
        }
        String baseUrl = cfg.baseUrl();
        if (cfg.mock()) {
            baseUrl = FakeLlmServer.startOnce().baseUrl();
            System.out.println("*** РЕЖИМ MOCK: відповіді й лічильники токенів ІМІТОВАНІ, до " + cfg.provider().title
                    + " запити не йдуть ***");
        }
        return switch (cfg.provider()) {
            case CLAUDE -> new ClaudeClient(cfg, baseUrl);
            case GEMINI -> new GeminiClient(cfg, baseUrl);
        };
    }
}

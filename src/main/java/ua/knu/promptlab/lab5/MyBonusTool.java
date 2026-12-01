package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Лабораторна 5, бонус (+5) — ВАШ ФАЙЛ. Свій інструмент над справжнім публічним API курсів валют НБУ:
 * <pre>
 * GET https://bank.gov.ua/NBUStatService/v1/statdirectory/exchange?valcode=EUR&amp;date=20261120&amp;json
 * → [{"r030": 978, "txt": "Євро", "rate": 47.80, "cc": "EUR", "exchangedate": "20.11.2026"}]
 * </pre>
 * HTTP-запит і розбір відповіді вже зроблено в {@link Nbu}; ваше завдання — інструмент для моделі: опис, параметри і що повернути.
 *
 * <p>Що зробити:
 * <ol>
 *   <li>напишіть {@link #DESCRIPTION} (що робить, коли викликати, у якому форматі дата і валюта, що робити з порожньою відповіддю);</li>
 *   <li>допишіть перевірку валюти у {@link #execute} (TODO нижче): код — 3 латинські літери; помилку поверніть моделі як {"error": "…"}.
 *       Дату (2026-11-20 / 20.11.2026 / 20261120 → YYYYMMDD) уже нормалізує {@link #toYyyymmdd};</li>
 *   <li>увімкніть: {@link #ENABLED} = true — і запустіть «Лаба 5» (бонус виконується після кроку 6, 1 звернення).</li>
 * </ol>
 * Звернення для перевірки: «Скільки гривень коштує 100 євро за курсом НБУ на 20 листопада 2026?». Увага: на майбутню дату НБУ курсу
 * не дає (порожній масив) — це теж «незвична відповідь», яку має пояснити ваш опис.
 */
public final class MyBonusTool {

    private MyBonusTool() {
    }

    /** TODO бонус: true — інструмент бачить модель (за замовчуванням вимкнено). */
    public static final boolean ENABLED = false;

    public static final String NAME = "get_exchange_rate";

    /** TODO бонус: опис інструмента для моделі. */
    public static final String DESCRIPTION = "Курс валюти НБУ на дату.";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 2026-11-20, 20.11.2026, 20261120 → «20261120»; інший формат — null. */
    public static String toYyyymmdd(String date) {
        String d = date == null ? "" : date.strip();
        if (d.matches("\\d{4}-\\d{2}-\\d{2}")) return d.replace("-", "");
        if (d.matches("\\d{2}\\.\\d{2}\\.\\d{4}")) return d.substring(6, 10) + d.substring(3, 5) + d.substring(0, 2);
        if (d.matches("\\d{8}")) return d;
        return null;
    }

    /** Параметри: currency (код валюти) і date. Можете уточнити описи параметрів. */
    public static JsonNode parameters() {
        ObjectNode s = JSON.createObjectNode();
        s.put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("currency").put("type", "string").put("description", "Код валюти, наприклад USD або EUR");
        p.putObject("date").put("type", "string").put("description", "Дата: YYYY-MM-DD, DD.MM.YYYY або YYYYMMDD");
        s.putArray("required").add("currency").add("date");
        return s;
    }

    /**
     * Виконання виклику: аргументи від моделі → запит до НБУ → результат для моделі (JSON-об'єкт).
     */
    public static JsonNode execute(JsonNode args, Nbu nbu) {
        String currency = args.path("currency").asText("").strip().toUpperCase(java.util.Locale.ROOT);
        String yyyymmdd = toYyyymmdd(args.path("date").asText(""));
        // TODO бонус: перевірте currency — рівно 3 латинські літери (USD, EUR, PLN); інакше поверніть {"error": "…"} з поясненням,
        //             яким має бути код, — модель виправить виклик. Самоперевірка бонусу (4 випадки) друкує «перевірка аргументів: k/4».
        if (yyyymmdd == null) {
            return JSON.createObjectNode().put("error", "дата має бути у форматі YYYY-MM-DD, DD.MM.YYYY або YYYYMMDD, наприклад 2026-11-20");
        }
        return nbu.rate(currency, yyyymmdd);
    }
}

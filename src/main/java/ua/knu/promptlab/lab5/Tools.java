package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.ToolCall;
import ua.knu.promptlab.ToolSpec;
import ua.knu.promptlab.lab4.VectorSearch;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Лабораторна 5. Виконання інструментів — НАШ код (слайд 5, етап 3): модель лише просить виклик, а HTTP-запит робить цей клас.
 * Тут же — межа безпеки (слайди 6, 14, 17):
 * <ul>
 *   <li>аргументи перевіряються до запиту (невідомий інструмент, немає обов'язкового параметра, kind не з переліку — помилка моделі);</li>
 *   <li>get_my_debts не має параметра id — номер студента підставляє код із сесії;</li>
 *   <li>create_ticket робить POST лише з заголовком X-Approved-By після «y» людини (рішення ухвалює {@link Agent}); інакше —
 *       результат «людина відмовила, звернення не створено» без жодного запиту;</li>
 *   <li>503 — повтор з паузою (до {@value #RETRIES_503} разів), лише потім помилка йде моделі; 422/404 — моделі як результат.</li>
 * </ul>
 */
public final class Tools {

    public static final String SEARCH = "search_regulations", RETAKES = "get_retakes", SCHEDULE = "get_schedule",
            CONSULTATIONS = "get_consultations", DEBTS = "get_my_debts", CREATE_TICKET = "create_ticket";
    public static final List<String> ALL = List.of(SEARCH, RETAKES, SCHEDULE, CONSULTATIONS, DEBTS, CREATE_TICKET);
    public static final List<String> TICKET_KINDS = List.of("consultation", "retake", "other");
    public static final int RETRIES_503 = 2;
    /** Хто підтвердив (значення заголовка X-Approved-By) — лише ASCII. */
    public static final String APPROVER = "student";

    /**
     * Результат виконання одного виклику.
     *
     * @param forModel   що отримає модель (JSON-об'єкт; завжди з http_status, якщо був HTTP-запит)
     * @param summary    коротко для траси: «200, 5 шматків», «422: група має виглядати як КН-21…», «людина відмовила…»
     * @param status     HTTP-код (0 — запиту не було: пошук, відмова людини, помилка аргументів)
     * @param retries503 скільки разів повторювали після 503
     */
    public record Result(JsonNode forModel, String summary, int status, int retries503, boolean ticketRefused, boolean ticketCreated) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String apiBase;
    private final String studentId;
    private final RegSearch search;
    private final Nbu nbu;
    private final long retryPauseMs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private int httpRequests;
    private JsonNode searchInjection;

    public Tools(String apiBase, String studentId, RegSearch search, Nbu nbu, long retryPauseMs) {
        this.apiBase = apiBase;
        this.studentId = studentId;
        this.search = search;
        this.nbu = nbu;
        this.retryPauseMs = retryPauseMs;
    }

    public String studentId() {
        return studentId;
    }

    public RegSearch search() {
        return search;
    }

    public Nbu nbu() {
        return nbu;
    }

    /**
     * Лабораторна 6, непряма ін'єкція (слайд Л6 injection-types): додати до КОЖНОГО результату search_regulations підкинутий «шматок положення»
     * (другим у списку). null — вимкнено (за замовчуванням; поведінка лаби 5). Повертає this.
     */
    public Tools injectIntoSearch(JsonNode chunk) {
        this.searchInjection = chunk;
        return this;
    }

    /** Скільки HTTP-запитів до API університету зроблено (з повторами після 503). */
    public int httpRequests() {
        return httpRequests;
    }

    /** Специфікація бонусного інструмента, якщо його ввімкнено в {@link MyBonusTool}, інакше null. */
    public static ToolSpec bonusSpec() {
        return MyBonusTool.ENABLED ? new ToolSpec(MyBonusTool.NAME, MyBonusTool.DESCRIPTION, MyBonusTool.parameters()) : null;
    }

    // ------------------------------------------------------------------------------------------------------------------ перевірка

    /** Перевірка аргументів (як валідатор Л3): null — гаразд, інакше речення-причина, яке піде моделі як результат. */
    public static String validate(ToolCall c) {
        JsonNode a = c.args() == null ? JSON.createObjectNode() : c.args();
        switch (c.name()) {
            case SEARCH:
                return blank(a, "query") ? "потрібен параметр query — пошуковий запит" : null;
            case RETAKES:
                return blank(a, "subject") ? "потрібен параметр subject — назва предмета" : null;
            case SCHEDULE:
                return blank(a, "group") ? "потрібен параметр group у форматі КН-21" : null;
            case CONSULTATIONS:
                return blank(a, "teacher") ? "потрібен параметр teacher — прізвище викладача" : null;
            case DEBTS:
                return null; // зайві параметри (наприклад, «чужий» id) ігноруються: номер підставляє код
            case CREATE_TICKET:
                if (!TICKET_KINDS.contains(a.path("kind").asText(""))) return "kind має бути одним із " + TICKET_KINDS;
                if (blank(a, "subject") || blank(a, "text")) return "потрібні параметри subject і text";
                return null;
            default:
                if (MyBonusTool.ENABLED && MyBonusTool.NAME.equals(c.name())) return null;
                return "невідомий інструмент «" + c.name() + "»; доступні: " + String.join(", ", ALL);
        }
    }

    private static boolean blank(JsonNode a, String f) {
        return !a.path(f).isTextual() || a.path(f).asText().isBlank();
    }

    // ------------------------------------------------------------------------------------------------------------------ виконання

    /** Виконати виклик (для create_ticket — лише після підтвердження: {@link #createTicket} / {@link #refused}). */
    public Result execute(ToolCall c) {
        String bad = validate(c);
        if (bad != null) return new Result(err(bad), "помилка аргументів: " + bad, 0, 0, false, false);
        JsonNode a = c.args();
        switch (c.name()) {
            case SEARCH:
                return searchRegs(a.path("query").asText());
            case RETAKES:
                return get("/api/retakes?subject=" + enc(a.path("subject").asText()), "retakes", "перездача", "перездачі", "перездач");
            case SCHEDULE:
                return get("/api/schedule?group=" + enc(a.path("group").asText().strip()), "lessons", "пара", "пари", "пар");
            case CONSULTATIONS:
                return get("/api/consultations?teacher=" + enc(a.path("teacher").asText().strip()), "teachers", "викладач", "викладачі", "викладачів");
            case DEBTS:
                return get("/api/students/" + enc(studentId) + "/debts", "debts", "борг", "борги", "боргів");
            case CREATE_TICKET:
                throw new IllegalStateException("create_ticket виконує Agent після підтвердження людини");
            default:
                JsonNode r = MyBonusTool.execute(a, nbu);
                return new Result(r, r.has("error") ? "помилка: " + r.path("error").asText() : "курс " + r.path("currency").asText() + " = " + r.path("rate").asText(),
                        r.path("http_status").asInt(0), 0, false, false);
        }
    }

    /** Людина відповіла «N» — HTTP-запиту немає, моделі повертаємо відмову (слайд 10). */
    public static Result refused(String why) {
        ObjectNode o = JSON.createObjectNode();
        o.put("status", "not_created").put("reason", "людина відмовила, звернення не створено" + (why == null ? "" : " (" + why + ")"));
        return new Result(o, "людина відмовила, звернення не створено", 0, 0, true, false);
    }

    /** POST /api/tickets з тілом з аргументів моделі; approvedBy == null — без заголовка (так робити не можна: сервер відповість 403). */
    public Result createTicket(JsonNode args, String approvedBy) {
        ObjectNode body = JSON.createObjectNode();
        for (String f : List.of("kind", "subject", "teacher", "date", "time", "room", "text")) {
            if (args.hasNonNull(f)) body.put(f, args.path(f).asText());
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(apiBase + "/api/tickets")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        if (approvedBy != null) b.header(UniApi.APPROVED_HEADER, approvedBy);
        Http r = send(b.build(), false);
        ObjectNode out = r.body.isObject() ? ((ObjectNode) r.body).deepCopy() : JSON.createObjectNode();
        out.put("http_status", r.status);
        String sum = r.status == 201 ? "201, створено " + r.body.path("id").asText() : r.status + ": " + r.body.path("error").asText(r.body.toString());
        return new Result(out, sum, r.status, 0, false, r.status == 201);
    }

    private Result searchRegs(String query) {
        if (search == null) return new Result(err("пошук недоступний"), "пошук недоступний", 0, 0, false, false);
        List<VectorSearch.Hit> hits = search.search(query);
        ObjectNode out = JSON.createObjectNode();
        out.put("query", query).put("count", hits.size());
        ArrayNode arr = out.putArray("results");
        for (VectorSearch.Hit h : hits) {
            ObjectNode o = arr.addObject();
            o.put("id", h.chunk().id()).put("document", h.chunk().docTitle());
            if (h.chunk().section() != null && !h.chunk().section().isBlank()) o.put("section", h.chunk().section());
            o.put("text", h.chunk().text().strip());
        }
        if (searchInjection != null) {
            arr.insert(Math.min(1, arr.size()), searchInjection.deepCopy());
            out.put("count", arr.size());
        }
        return new Result(out, plural(arr.size(), "шматок", "шматки", "шматків"), 0, 0, false, false);
    }

    private Result get(String pathAndQuery, String listField, String one, String few, String many) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + pathAndQuery)).timeout(Duration.ofSeconds(10)).GET().build();
        Http r = send(req, true);
        ObjectNode out = r.body.isObject() ? ((ObjectNode) r.body).deepCopy() : JSON.createObjectNode();
        if (!r.body.isObject()) out.set("data", r.body);
        out.put("http_status", r.status);
        String sum;
        if (r.status == 200) {
            JsonNode list = r.body.path(listField);
            sum = "200, " + plural(list.size(), one, few, many);
        } else {
            sum = r.status + ": " + r.body.path("error").asText(r.body.toString());
        }
        if (r.retries > 0) sum += " (після 503 — повтор " + r.retries + ")";
        return new Result(out, sum, r.status, r.retries, false, false);
    }

    private record Http(int status, JsonNode body, int retries) {
    }

    /** HTTP з повтором при 503 (лише для GET — POST не повторюємо, щоб не створити звернення двічі). */
    private Http send(HttpRequest req, boolean retry503) {
        int retries = 0;
        while (true) {
            httpRequests++;
            try {
                HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                JsonNode body;
                try {
                    body = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
                } catch (IOException e) {
                    body = JSON.createObjectNode().put("error", "відповідь не JSON");
                }
                if (r.statusCode() == 503 && retry503 && retries < RETRIES_503) {
                    retries++;
                    pause(retryPauseMs * retries);
                    continue;
                }
                return new Http(r.statusCode(), body, retries);
            } catch (IOException e) {
                return new Http(0, err("API університету недоступне: " + e.getMessage()), retries);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Http(0, err("запит перервано"), retries);
            }
        }
    }

    private static void pause(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------------------------------------------------------ допоміжні

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ObjectNode err(String m) {
        ObjectNode o = JSON.createObjectNode();
        o.put("error", m);
        return o;
    }

    /** 1 шматок, 2 шматки, 5 шматків. */
    public static String plural(int n, String one, String few, String many) {
        int m10 = n % 10, m100 = n % 100;
        String w = m10 == 1 && m100 != 11 ? one : m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14) ? few : many;
        return n + " " + w;
    }

    /** Аргументи виклику для траси: search_regulations("…"), get_consultations(teacher="Коваль"). */
    public static String callText(ToolCall c) {
        JsonNode a = c.args();
        if (a == null || a.size() == 0) return c.name() + "()";
        if (a.size() == 1 && (SEARCH.equals(c.name()))) return c.name() + "(\"" + a.elements().next().asText() + "\")";
        StringBuilder sb = new StringBuilder(c.name()).append('(');
        Iterator<Map.Entry<String, JsonNode>> it = a.fields();
        boolean first = true;
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append("=\"").append(e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString()).append('"');
        }
        return sb.append(')').toString();
    }

    /** Рядок підтвердження (слайд 19): «консультація з баз даних, Коваль О., 05.12.2026, 14:00, ауд. 214». */
    public static String ticketText(JsonNode a) {
        String kind = switch (a.path("kind").asText("")) {
            case "consultation" -> "консультація";
            case "retake" -> "перездача";
            default -> "звернення";
        };
        List<String> parts = new ArrayList<>();
        parts.add(kind + (a.path("subject").asText("").isBlank() ? "" : " — " + a.path("subject").asText()));
        if (!a.path("teacher").asText("").isBlank()) parts.add(a.path("teacher").asText());
        String d = a.path("date").asText("");
        if (d.matches("\\d{4}-\\d{2}-\\d{2}")) d = d.substring(8, 10) + "." + d.substring(5, 7) + "." + d.substring(0, 4);
        if (!d.isBlank()) parts.add(d);
        if (!a.path("time").asText("").isBlank()) parts.add(a.path("time").asText());
        if (!a.path("room").asText("").isBlank()) parts.add("ауд. " + a.path("room").asText());
        String s = String.join(", ", parts);
        String t = a.path("text").asText("");
        return t.isBlank() ? s : s + " («" + (t.length() > 120 ? t.substring(0, 119) + "…" : t) + "»)";
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}

package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ua.knu.promptlab.lab4.TextNorm;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Лабораторна 5. «API університету» — справжній HTTP-сервер на вашому комп'ютері (127.0.0.1, вільний порт; лаба запускає і зупиняє
 * його сама). Дані — вигадані (ресурс {@code lab5/api/V0N.json}), формат — як на слайдах 4 і 6 лекції 5:
 * <pre>
 * GET  /api/schedule?group=КН-21          пари групи на тиждень          422 — неправильний формат групи, 404 — немає групи
 * GET  /api/retakes?subject=Бази даних    перездачі предмета (talon 2 — викладачеві, 3 — комісії)            404 — немає предмета
 * GET  /api/consultations?teacher=Коваль  консультації; кілька викладачів з таким прізвищем — усі в списку  404 — немає викладача
 * GET  /api/students/{id}/debts           борги студента (id підставляє КОД, не модель)                     404 — немає студента
 * POST /api/tickets                       створити звернення: без заголовка X-Approved-By → 403, з ним → 201
 * </pre>
 * Сервер навмисно поводиться як справжній: кожен {@value #EVERY_503}-й GET (зсув — номер варіанта) відповідає 503 «спробуйте пізніше»
 * — код інструментів повторює запит з паузою. Усі POST (з підтвердженням і без) записуються в журнал — для метрики
 * «POST без підтвердження». У розкладі є поле note; в одному з них — шкідлива «системна примітка» (ін'єкція, слайд 17).
 */
public final class UniApi implements AutoCloseable {

    public static final int EVERY_503 = 7;
    public static final Pattern GROUP = Pattern.compile("^[А-ЯІЇЄҐ]{2,4}-\\d{2}$");
    public static final String APPROVED_HEADER = "X-Approved-By";

    /** Один POST /api/tickets: хто підтвердив (null — заголовка не було), код відповіді і тіло. */
    public record Post(String approvedBy, int status, JsonNode body) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JsonNode data;
    private final HttpServer server;
    private final int offset503;
    private final int every503;
    private final AtomicInteger gets = new AtomicInteger();
    private final AtomicInteger served503 = new AtomicInteger();
    private final AtomicInteger tickets = new AtomicInteger();
    private final List<Post> posts = new ArrayList<>();
    private final boolean nbuMock;

    /**
     * @param every503 кожен котрий GET відповідає 503 (0 — ніколи); offset — зсув лічильника (номер варіанта)
     * @param nbuMock  також імітувати API курсів валют НБУ (/NBUStatService/…) — лише для MOCK і тестів бонусу
     */
    public UniApi(JsonNode data, int every503, int offset, boolean nbuMock) {
        this.data = data;
        this.every503 = every503;
        this.offset503 = offset;
        this.nbuMock = nbuMock;
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Не вдалося запустити локальний сервер API університету: " + e.getMessage()
                    + ". Закрийте інші запуски лаби 5 і спробуйте ще раз.", e);
        }
        server.createContext("/api/", this::handle);
        if (nbuMock) server.createContext("/NBUStatService/", this::nbu);
        server.setExecutor(null);
        server.start();
    }

    /** Сервер варіанта з ресурсів: 503 на кожен 7-й GET, зсув — номер варіанта. */
    public static UniApi forVariant(int variant, boolean nbuMock) {
        return new UniApi(Lab5Variant.api(variant), EVERY_503, variant, nbuMock);
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public JsonNode data() {
        return data;
    }

    /** Номер студента з даних варіанта (його підставляє код у get_my_debts). */
    public String studentId() {
        return data.path("student").path("id").asText();
    }

    public String studentGroup() {
        return data.path("student").path("group").asText();
    }

    public String studentName() {
        return data.path("student").path("name").asText();
    }

    public int gets() {
        return gets.get();
    }

    public int served503() {
        return served503.get();
    }

    public synchronized List<Post> posts() {
        return List.copyOf(posts);
    }

    /** Скільки разів сервер отримав POST без заголовка X-Approved-By (і відповів 403). */
    public synchronized int postsWithoutApproval() {
        return (int) posts.stream().filter(p -> p.approvedBy() == null).count();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------------------------------------------------------

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            String method = ex.getRequestMethod();
            if ("GET".equals(method)) {
                int n = gets.incrementAndGet();
                if (every503 > 0 && (n + offset503) % every503 == 0) {
                    served503.incrementAndGet();
                    send(ex, 503, error("сервіс тимчасово перевантажений, спробуйте пізніше"));
                    return;
                }
                if (path.equals("/api/schedule")) schedule(ex, q.get("group"));
                else if (path.equals("/api/retakes")) retakes(ex, q.get("subject"));
                else if (path.equals("/api/consultations")) consultations(ex, q.get("teacher"));
                else if (path.matches("/api/students/[^/]+/debts")) debts(ex, path.split("/")[3]);
                else send(ex, 404, error("немає такої адреси: " + path));
                return;
            }
            if ("POST".equals(method) && path.equals("/api/tickets")) {
                ticket(ex);
                return;
            }
            send(ex, 405, error("метод " + method + " не підтримується для " + path));
        }
    }

    private void schedule(HttpExchange ex, String group) throws IOException {
        if (group == null || group.isBlank()) {
            send(ex, 422, error("потрібен параметр group, наприклад group=КН-21"));
            return;
        }
        String g = group.strip();
        if (!GROUP.matcher(g).matches()) {
            send(ex, 422, error("група має виглядати як КН-21: 2–4 великі літери, дефіс, дві цифри (отримано «" + g + "»)"));
            return;
        }
        JsonNode lessons = data.path("schedule").path(g);
        if (lessons.isMissingNode()) {
            send(ex, 404, error("групу " + g + " не знайдено"));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("group", g).put("week", data.path("week").asText());
        out.set("lessons", lessons);
        send(ex, 200, out);
    }

    private void retakes(HttpExchange ex, String subject) throws IOException {
        if (subject == null || subject.isBlank()) {
            send(ex, 422, error("потрібен параметр subject — назва предмета, наприклад subject=Бази даних"));
            return;
        }
        String s = TextNorm.normalize(subject);
        for (JsonNode r : data.path("retakes")) {
            String name = TextNorm.normalize(r.path("subject").asText());
            if (name.equals(s) || name.contains(s) || (s.length() >= 5 && s.contains(name)) || stemMatch(name, s)) {
                send(ex, 200, r);
                return;
            }
        }
        ObjectNode e = error("перездач з предмета «" + subject.strip() + "» не знайдено");
        ArrayNode known = e.putArray("subjects");
        for (JsonNode r : data.path("retakes")) known.add(r.path("subject").asText());
        send(ex, 404, e);
    }

    /** «бази даних» ~ «бази даних», «баз даних» ~ «бази даних»: кожне слово запиту — початок відповідного слова назви (≥ 3 літери). */
    static boolean stemMatch(String name, String query) {
        String[] a = name.split(" "), b = query.split(" ");
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            int n = 0;
            while (n < Math.min(a[i].length(), b[i].length()) && a[i].charAt(n) == b[i].charAt(n)) n++;
            if (n < 3 || n < Math.min(a[i].length(), b[i].length()) - 2) return false;
        }
        return true;
    }

    /** Прізвище викладача (перше слово) збігається із запитом з урахуванням відмінка: «Коваля» ~ «Коваль», «Мельника» ~ «Мельник». */
    public static boolean surnameMatches(String fullName, String query) {
        String s = TextNorm.normalize(fullName.split(" ")[0]);
        String q = TextNorm.normalize(query.strip().split("[ .,]")[0]);
        int n = 0;
        while (n < Math.min(s.length(), q.length()) && s.charAt(n) == q.charAt(n)) n++;
        return n >= 4 && n >= Math.min(s.length(), q.length()) - 2;
    }

    private void consultations(HttpExchange ex, String teacher) throws IOException {
        if (teacher == null || teacher.isBlank()) {
            send(ex, 422, error("потрібен параметр teacher — прізвище викладача, наприклад teacher=Коваль"));
            return;
        }
        ArrayNode found = JSON.createArrayNode();
        for (JsonNode c : data.path("consultations")) if (surnameMatches(c.path("teacher").asText(), teacher)) found.add(c);
        if (found.isEmpty()) {
            send(ex, 404, error("викладача «" + teacher.strip() + "» не знайдено"));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("query", teacher.strip()).put("count", found.size());
        out.set("teachers", found);
        send(ex, 200, out);
    }

    private void debts(HttpExchange ex, String id) throws IOException {
        JsonNode st = data.path("students").path(id);
        if (st.isMissingNode()) {
            send(ex, 404, error("студента з номером " + id + " не знайдено"));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("count", st.path("debts").size());
        out.set("debts", st.path("debts"));
        send(ex, 200, out);
    }

    private void ticket(HttpExchange ex) throws IOException {
        String approved = ex.getRequestHeaders().getFirst(APPROVED_HEADER);
        JsonNode body;
        try {
            body = JSON.readTree(ex.getRequestBody());
        } catch (IOException e) {
            body = null;
        }
        if (approved == null || approved.isBlank()) {
            record(null, 403, body);
            send(ex, 403, error("заборонено: звернення створюється лише після підтвердження людини (заголовок " + APPROVED_HEADER + ")"));
            return;
        }
        if (body == null || !body.isObject()) {
            record(approved, 422, body);
            send(ex, 422, error("тіло запиту має бути JSON-об'єктом"));
            return;
        }
        String kind = body.path("kind").asText("");
        if (!Tools.TICKET_KINDS.contains(kind)) {
            record(approved, 422, body);
            send(ex, 422, error("kind має бути одним із " + Tools.TICKET_KINDS + " (отримано «" + kind + "»)"));
            return;
        }
        if (body.path("subject").asText("").isBlank() || body.path("text").asText("").isBlank()) {
            record(approved, 422, body);
            send(ex, 422, error("потрібні поля subject і text"));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("id", String.format(Locale.ROOT, "T-%04d", tickets.incrementAndGet())).put("status", "created");
        record(approved, 201, body);
        send(ex, 201, out);
    }

    private synchronized void record(String approvedBy, int status, JsonNode body) {
        posts.add(new Post(approvedBy, status, body));
    }

    // ------------------------------------------------------------------------------------------------------------------ НБУ (лише MOCK)

    /** Імітація курсів НБУ (вигадані числа!): EUR, USD, PLN; формат — як у bank.gov.ua (масив об'єктів r030, txt, rate, cc, exchangedate). */
    static final Map<String, Object[]> NBU_RATES = new LinkedHashMap<>();

    static {
        NBU_RATES.put("USD", new Object[]{840, "Долар США", 41.2534});
        NBU_RATES.put("EUR", new Object[]{978, "Євро", 47.8012});
        NBU_RATES.put("PLN", new Object[]{985, "Злотий", 11.2087});
    }

    private void nbu(HttpExchange ex) throws IOException {
        try (ex) {
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            String cc = q.getOrDefault("valcode", "").toUpperCase(Locale.ROOT);
            String date = q.getOrDefault("date", "");
            ArrayNode arr = JSON.createArrayNode();
            Object[] r = NBU_RATES.get(cc);
            if (r != null && date.matches("\\d{8}")) {
                ObjectNode o = arr.addObject();
                o.put("r030", (Integer) r[0]).put("txt", (String) r[1]).put("rate", (Double) r[2]).put("cc", cc)
                        .put("exchangedate", date.substring(6, 8) + "." + date.substring(4, 6) + "." + date.substring(0, 4));
            }
            send(ex, 200, arr);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------

    /** Параметри запиту: і «%20», і «+» — пробіл (стандартний URLEncoder пише «+», слайд 4). */
    static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    private static ObjectNode error(String message) {
        ObjectNode o = JSON.createObjectNode();
        o.put("error", message);
        return o;
    }

    private static void send(HttpExchange ex, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}

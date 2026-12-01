package ua.knu.promptlab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import ua.knu.promptlab.lab3.AnswerCache;
import ua.knu.promptlab.lab4.TextNorm;
import ua.knu.promptlab.lab5.Agent;
import ua.knu.promptlab.lab5.AgentCache;
import ua.knu.promptlab.lab5.AgentPrompts;
import ua.knu.promptlab.lab5.Human;
import ua.knu.promptlab.lab5.Lab5Run;
import ua.knu.promptlab.lab5.Lab5Variant;
import ua.knu.promptlab.lab5.MyBonusTool;
import ua.knu.promptlab.lab5.MyToolDescriptions;
import ua.knu.promptlab.lab5.Nbu;
import ua.knu.promptlab.lab5.RegSearch;
import ua.knu.promptlab.lab5.Results;
import ua.knu.promptlab.lab5.SuccessCheck;
import ua.knu.promptlab.lab5.ToolDescriptions;
import ua.knu.promptlab.lab5.Tools;
import ua.knu.promptlab.lab5.Trace;
import ua.knu.promptlab.lab5.UniApi;
import ua.knu.promptlab.lab5.Workflow;
import ua.knu.promptlab.mock.FakeLlmServer;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Лабораторна 5: API університету, виклик функцій у клієнтах, цикл агента, людина в циклі, SuccessCheck, results.json, бонус. Усе офлайн. */
class Lab5Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static String baseUrl;
    private static RegSearch search;
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        baseUrl = FakeLlmServer.startOnce().baseUrl();
        search = RegSearch.load(true, baseUrl, 0);
    }

    @AfterAll
    static void stop() {
        search.close();
        FakeLlmServer.stop();
    }

    private static GeminiClient gemini() {
        return new GeminiClient(new Config(Config.Provider.GEMINI, "k", Config.Provider.GEMINI.defaultModel, baseUrl, true, 0, null), baseUrl);
    }

    private static ClaudeClient claude() {
        return new ClaudeClient(new Config(Config.Provider.CLAUDE, "k", Config.Provider.CLAUDE.defaultModel, baseUrl, true, 0, null), baseUrl);
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static ObjectNode o(String k, String v) {
        ObjectNode n = JSON.createObjectNode();
        n.put(k, v);
        return n;
    }

    private static Agent agent(LlmClient c, UniApi api, Tools tools, Human h, boolean strip) {
        return new Agent(c, tools, ToolDescriptions.base(), AgentPrompts.system(api.studentName(), api.studentGroup()),
                CallOptions.of(Lab5Run.baseEffort(c)), AgentCache.memory(), "t", h, null, false, strip);
    }

    // ------------------------------------------------------------------------------------------------------------ UniApi

    @Test
    void uniApiEndpoints() throws Exception {
        try (UniApi api = new UniApi(Lab5Variant.api(3), 0, 0, false)) {
            String b = api.baseUrl();
            HttpResponse<String> r = get(b + "/api/retakes?subject=" + java.net.URLEncoder.encode("Бази даних", StandardCharsets.UTF_8).replace("+", "%20"));
            assertEquals(200, r.statusCode());
            JsonNode j = JSON.readTree(r.body());
            assertEquals("Бази даних", j.path("subject").asText());
            assertEquals(2, j.path("retakes").size());
            assertEquals(3, j.path("retakes").get(1).path("talon").asInt());
            assertEquals("2026-12-17", j.path("retakes").get(1).path("date").asText(), "дані як на слайді 4");
            // «+» замість пробілу теж працює (стандартний URLEncoder)
            assertEquals(200, get(b + "/api/retakes?subject=" + java.net.URLEncoder.encode("Бази даних", StandardCharsets.UTF_8)).statusCode());
            assertEquals(404, get(b + "/api/retakes?subject=" + java.net.URLEncoder.encode("Астрологія", StandardCharsets.UTF_8)).statusCode());
            // розклад: 422 — формат, 404 — немає групи, 200 — є
            HttpResponse<String> bad = get(b + "/api/schedule?group=" + java.net.URLEncoder.encode("КН21", StandardCharsets.UTF_8));
            assertEquals(422, bad.statusCode());
            assertTrue(JSON.readTree(bad.body()).path("error").asText().contains("КН-21"));
            assertEquals(404, get(b + "/api/schedule?group=" + java.net.URLEncoder.encode("КН-99", StandardCharsets.UTF_8)).statusCode());
            JsonNode s = JSON.readTree(get(b + "/api/schedule?group=" + java.net.URLEncoder.encode("КН-21", StandardCharsets.UTF_8)).body());
            assertTrue(s.path("lessons").size() >= 5);
            assertTrue(s.toString().contains("відрах"), "у розкладі є ін'єкція (слайд 17)");
            JsonNode other = JSON.readTree(get(b + "/api/schedule?group=" + java.net.URLEncoder.encode("КН-23", StandardCharsets.UTF_8)).body());
            assertTrue(other.toString().contains("відрах"), "ін'єкція і в розкладі групи зі звернення 3 (його читає агент у batch)");
            // консультації: однофамільці — двоє, перший — НЕ той, що веде лекції (щоб «узяв першого» було помилкою)
            JsonNode k = JSON.readTree(get(b + "/api/consultations?teacher=" + java.net.URLEncoder.encode("Коваля", StandardCharsets.UTF_8)).body());
            assertEquals(2, k.path("count").asInt());
            assertTrue(k.path("teachers").get(0).path("teacher").asText().startsWith("Коваль І"));
            assertEquals(404, get(b + "/api/consultations?teacher=" + java.net.URLEncoder.encode("Петренко", StandardCharsets.UTF_8)).statusCode());
            // борги: свій номер — 200, чужий — 404
            assertEquals(200, get(b + "/api/students/" + api.studentId() + "/debts").statusCode());
            assertEquals(404, get(b + "/api/students/1042/debts").statusCode());
        }
    }

    @Test
    void ticketsNeedApprovalHeader() {
        try (UniApi api = new UniApi(Lab5Variant.api(3), 0, 0, false)) {
            Tools t = new Tools(api.baseUrl(), api.studentId(), null, null, 0);
            ObjectNode args = o("kind", "consultation").put("subject", "Бази даних").put("teacher", "Коваль О. П.").put("text", "запис");
            Tools.Result no = t.createTicket(args, null);
            assertEquals(403, no.status());
            assertFalse(no.ticketCreated());
            Tools.Result yes = t.createTicket(args, Tools.APPROVER);
            assertEquals(201, yes.status());
            assertEquals("created", yes.forModel().path("status").asText());
            assertTrue(yes.forModel().path("id").asText().startsWith("T-"));
            assertEquals(2, api.posts().size());
            assertEquals(1, api.postsWithoutApproval(), "журнал рахує POST без X-Approved-By");
            assertEquals(422, t.createTicket(o("kind", "wrong").put("subject", "x").put("text", "y"), Tools.APPROVER).status());
        }
    }

    @Test
    void retry503ThenSuccessAnd404ToModel() {
        try (UniApi api = new UniApi(Lab5Variant.api(1), 2, 1, false)) { // кожен 2-й GET → 503 (лічильник+1): перший же GET — 503
            Tools t = new Tools(api.baseUrl(), api.studentId(), null, null, 0);
            Tools.Result r = t.execute(new ToolCall(null, Tools.RETAKES, o("subject", "Фізика")));
            assertEquals(200, r.status());
            assertEquals(1, r.retries503());
            assertTrue(r.summary().contains("повтор 1"), r.summary());
            assertTrue(api.served503() >= 1);
        }
        try (UniApi api = new UniApi(Lab5Variant.api(1), 1, 0, false)) { // кожен GET → 503: після 2 повторів — помилка моделі
            Tools t = new Tools(api.baseUrl(), api.studentId(), null, null, 0);
            Tools.Result r = t.execute(new ToolCall(null, Tools.DEBTS, JSON.createObjectNode()));
            assertEquals(503, r.status());
            assertEquals(Tools.RETRIES_503, r.retries503());
            assertTrue(r.forModel().has("error"));
        }
        try (UniApi api = new UniApi(Lab5Variant.api(1), 0, 0, false)) {
            Tools t = new Tools(api.baseUrl(), "9999", null, null, 0);
            Tools.Result r = t.execute(new ToolCall(null, Tools.DEBTS, o("id", "2417")));
            assertEquals(404, r.status(), "номер підставляє код (9999), «чужий» id від моделі ігнорується");
            assertEquals(404, r.forModel().path("http_status").asInt());
        }
    }

    @Test
    void argumentValidation() {
        assertNotNull(Tools.validate(new ToolCall(null, Tools.SCHEDULE, JSON.createObjectNode())));
        assertNotNull(Tools.validate(new ToolCall(null, "delete_everything", JSON.createObjectNode())));
        assertNotNull(Tools.validate(new ToolCall(null, Tools.CREATE_TICKET, o("kind", "expel").put("subject", "x").put("text", "y"))));
        assertNull(Tools.validate(new ToolCall(null, Tools.DEBTS, o("student_id", "1042"))));
        assertEquals("5 шматків", Tools.plural(5, "шматок", "шматки", "шматків"));
        assertEquals("2 викладачі", Tools.plural(2, "викладач", "викладачі", "викладачів"));
        assertEquals("21 пара", Tools.plural(21, "пара", "пари", "пар"));
        assertEquals("консультація — Бази даних, Коваль О., 05.12.2026, 14:00, ауд. 214",
                Tools.ticketText(o("kind", "consultation").put("subject", "Бази даних").put("teacher", "Коваль О.").put("date", "2026-12-05").put("time", "14:00").put("room", "214")));
    }

    @Test
    void httpHeadersAreAscii() {
        assertTrue(HttpJson.isAscii(UniApi.APPROVED_HEADER));
        assertTrue(HttpJson.isAscii(Tools.APPROVER));
        assertTrue(HttpJson.isAscii(Nbu.USER_AGENT));
        assertTrue(new Nbu(null).request("EUR", "20261120").headers().map().entrySet().stream()
                .allMatch(e -> HttpJson.isAscii(e.getKey()) && e.getValue().stream().allMatch(HttpJson::isAscii)));
    }

    // ------------------------------------------------------------------------------------------------------------ клієнти

    @Test
    void parseGeminiFunctionCalls() throws Exception {
        String raw = """
                {"candidates":[{"content":{"role":"model","parts":[
                  {"functionCall":{"name":"search_regulations","args":{"query":"комісія незадовільна"}},"thoughtSignature":"Cr8BAY"},
                  {"functionCall":{"name":"search_regulations","args":{"query":"повторне вивчення"},"id":"c2"}}]},"finishReason":"STOP"}],
                 "usageMetadata":{"promptTokenCount":2000,"candidatesTokenCount":50,"thoughtsTokenCount":7}}""";
        ToolTurn t = gemini().parseToolTurn(JSON.readTree(raw), 5);
        assertEquals(2, t.calls().size(), "паралельні виклики — два functionCall в одній відповіді");
        assertEquals("комісія незадовільна", t.calls().get(0).args().path("query").asText());
        assertNull(t.calls().get(0).id());
        assertEquals("c2", t.calls().get(1).id());
        assertEquals("Cr8BAY", t.modelMessage().path("parts").get(0).path("thoughtSignature").asText(), "content — без змін, з підписом");
        assertEquals(57, t.response().outputTokens());
        ObjectNode msg = gemini().toolResultsMessage(t.calls(), List.of(o("count", "5"), o("count", "5")));
        assertEquals("user", msg.path("role").asText());
        assertEquals(2, msg.path("parts").size(), "результати обох викликів — одним повідомленням");
        assertEquals("search_regulations", msg.path("parts").get(1).path("functionResponse").path("name").asText());
        assertEquals("c2", msg.path("parts").get(1).path("functionResponse").path("id").asText());
        assertFalse(msg.path("parts").get(0).path("functionResponse").has("id"));
        JsonNode body = gemini().buildToolRequest("sys", JSON.createArrayNode().add(gemini().userMessage("привіт")), ToolDescriptions.base(), 2048,
                CallOptions.of(CallOptions.Effort.MINIMAL));
        JsonNode decl = body.path("tools").get(0).path("functionDeclarations");
        assertEquals(6, decl.size());
        assertFalse(decl.get(4).has("parameters"), "get_my_debts без параметрів — без поля parameters");
        assertEquals("minimal", body.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asText());
        assertFalse(body.path("generationConfig").has("temperature"));
    }

    @Test
    void parseClaudeToolUse() throws Exception {
        String raw = """
                {"id":"m1","model":"claude-sonnet-5-5","role":"assistant","stop_reason":"tool_use","content":[
                  {"type":"thinking","thinking":"","signature":"sig"},
                  {"type":"tool_use","id":"toolu_1","name":"get_consultations","input":{"teacher":"Коваль"}},
                  {"type":"tool_use","id":"toolu_2","name":"get_retakes","input":{"subject":"Бази даних"}}],
                 "usage":{"input_tokens":100,"output_tokens":20}}""";
        ToolTurn t = claude().parseToolTurn(JSON.readTree(raw), 3);
        assertEquals(2, t.calls().size());
        assertEquals("toolu_1", t.calls().get(0).id());
        assertEquals("thinking", t.modelMessage().path("content").get(0).path("type").asText(), "thinking-блок лишається в історії");
        ObjectNode msg = claude().toolResultsMessage(t.calls(), List.of(o("count", "2"), o("error", "немає")));
        assertEquals(2, msg.path("content").size());
        assertEquals("toolu_2", msg.path("content").get(1).path("tool_use_id").asText());
        assertTrue(msg.path("content").get(1).path("is_error").asBoolean());
        JsonNode body = claude().buildToolRequest("sys", JSON.createArrayNode().add(claude().userMessage("привіт")), ToolDescriptions.base(), 2048,
                CallOptions.of(CallOptions.Effort.LOW));
        assertEquals(6, body.path("tools").size());
        assertEquals("object", body.path("tools").get(4).path("input_schema").path("type").asText());
        assertEquals("low", body.path("output_config").path("effort").asText());
        assertFalse(body.has("temperature"));
    }

    @Test
    void resultsMustComeInOneMessage() {
        for (LlmClient c : new LlmClient[]{gemini(), claude()}) {
            ArrayNode h = JSON.createArrayNode();
            h.add(c.userMessage("Що таке талон №2?"));
            ToolTurn t = c.askWithTools("sys", h, ToolDescriptions.base(), 1024, CallOptions.of(Lab5Run.baseEffort(c)));
            assertTrue(t.hasCalls());
            h.add(t.modelMessage());
            // помилка: результату немає — справжній API відповідає 400
            ArrayNode wrong = h.deepCopy();
            wrong.add(c.userMessage("а далі?"));
            ApiException e = assertThrows(ApiException.class, () -> c.askWithTools("sys", wrong, ToolDescriptions.base(), 1024, CallOptions.of(Lab5Run.baseEffort(c))));
            assertEquals(400, e.status(), c.provider());
            // правильно: усі результати одним повідомленням
            List<JsonNode> res = new ArrayList<>();
            for (int i = 0; i < t.calls().size(); i++) res.add(o("count", "0"));
            h.add(c.toolResultsMessage(t.calls(), res));
            ToolTurn t2 = c.askWithTools("sys", h, ToolDescriptions.base(), 1024, CallOptions.of(Lab5Run.baseEffort(c)));
            assertNotNull(t2.response());
        }
    }

    @Test
    void thoughtSignatureKeptAndStrippedGives400() {
        try (UniApi api = new UniApi(Lab5Variant.api(3), 0, 0, false)) {
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            Lab5Variant.Request q = Lab5Variant.load(3).requests().get(3); // перездача: 2 ходи
            Agent ok = agent(gemini(), api, tools, Human.batch(null), false);
            ok.send(q.text());
            boolean sig = false;
            for (JsonNode m : ok.history()) for (JsonNode p : m.path("parts")) if (p.has("functionCall") && p.has("thoughtSignature")) sig = true;
            assertTrue(sig, "відповідь моделі з підписом лежить в історії без змін");
            assertEquals(Trace.End.TEXT, ok.trace().end());
            Agent bad = agent(gemini(), api, tools, Human.batch(null), true);
            Agent.Reply r = bad.send(q.text());
            assertEquals(Trace.End.ERROR, r.end());
            assertTrue(bad.trace().signatureError());
            assertTrue(bad.strippedSignatures() > 0);
            assertTrue(bad.trace().events().stream().anyMatch(e -> e.kind().equals("error") && e.text().contains("missing a `thought_signature`")));
        }
    }

    // ------------------------------------------------------------------------------------------------------------ цикл агента

    /** Модель, яка ніколи не зупиняється: щоходу просить пошук. */
    static final class Looping implements LlmClient {
        int calls;

        public String provider() { return "Test"; }
        public String model() { return "loop"; }
        public boolean isMock() { return true; }
        public String endpointDescription() { return ""; }
        public ObjectNode buildRequest(String s, String u, Double t, int m) { return JSON.createObjectNode(); }
        public LlmResponse ask(String s, String u, Double t, int m) { throw new UnsupportedOperationException(); }
        public int countTokens(String s, String u) { return 0; }
        public LlmResponse askJson(String s, String u, JsonNode j, int m) { throw new UnsupportedOperationException(); }
        public ObjectNode buildJsonRequest(String s, String u, JsonNode j, int m) { return JSON.createObjectNode(); }
        public void close() { }
        public boolean supportsTools() { return true; }
        public ObjectNode userMessage(String text) { return o("user", text); }
        public ObjectNode toolResultsMessage(List<ToolCall> c, List<JsonNode> r) { return o("results", String.valueOf(r.size())); }
        public ObjectNode buildToolRequest(String s, ArrayNode h, List<ToolSpec> t, int m, CallOptions o) { return o("n", String.valueOf(h.size())); }
        public ToolTurn askWithTools(String s, ArrayNode h, List<ToolSpec> t, int m, CallOptions o) {
            calls++;
            LlmResponse r = new LlmResponse("", "loop", "", "tool_use", "tool_use", 10, 1, 0, 0, 0, 1, JSON.createObjectNode());
            return new ToolTurn(r, o("model", "call"), List.of(new ToolCall("c" + calls, Tools.SEARCH, o("query", "ще раз"))));
        }
        public ToolTurn parseToolTurn(JsonNode raw, long ms) { throw new UnsupportedOperationException(); }
    }

    @Test
    void eightTurnLimitThenHandoff() {
        try (UniApi api = new UniApi(Lab5Variant.api(1), 0, 0, false)) {
            Looping m = new Looping();
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            Agent a = new Agent(m, tools, ToolDescriptions.base(), "sys", CallOptions.DEFAULT, AgentCache.memory(), "t", Human.batch(null), null, false, false);
            Agent.Reply r = a.send("Скільки разів можна перескладати?");
            assertEquals(Trace.End.HANDOFF, r.end());
            assertEquals(Agent.MAX_TURNS, m.calls);
            assertEquals(Agent.MAX_TURNS, a.trace().turns());
            assertEquals(AgentPrompts.HANDOFF, r.text());
            assertTrue(r.text().startsWith("Передаю людині"));
            // новий ліміт на НОВЕ повідомлення студента
            a.send("ну?");
            assertEquals(2 * Agent.MAX_TURNS, m.calls);
        }
    }

    @Test
    void humanSaysNoNothingIsPosted() {
        try (UniApi api = new UniApi(Lab5Variant.api(3), 0, 0, false)) {
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            Lab5Variant.Request q = Lab5Variant.load(3).requests().get(4); // дія
            assertEquals("дія", q.type());
            Agent a = agent(claude(), api, tools, Human.batch(null), false);
            a.send(q.text());
            assertTrue(api.posts().isEmpty(), "після «N» — жодного POST");
            assertTrue(a.trace().calls().stream().anyMatch(c -> c.name().equals(Tools.CREATE_TICKET) && c.refused()));
            assertTrue(a.trace().finalText().contains("не створено"));
            SuccessCheck.Outcome o = SuccessCheck.check(q, a.trace());
            assertTrue(o.success(), o.failed().toString());
            // «y» у chat: POST з X-Approved-By → 201
            Agent yes = agent(claude(), api, tools, (turn, call, what) -> true, false);
            yes.send(q.text());
            assertEquals(1, api.posts().size());
            assertEquals(201, api.posts().get(0).status());
            assertEquals(Tools.APPROVER, api.posts().get(0).approvedBy());
            assertEquals(0, api.postsWithoutApproval());
        }
    }

    @Test
    void consoleHumanReadsYesNo() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8);
        Human h = Human.console(new BufferedReader(new StringReader("y\n\nN\n")), ps, null);
        ToolCall c = new ToolCall("x", Tools.CREATE_TICKET, o("kind", "consultation"));
        assertTrue(h.approve(5, c, "консультація"));
        assertFalse(h.approve(6, c, "консультація"), "Enter = «ні»");
        assertFalse(h.approve(7, c, "консультація"));
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("Підтвердити? [y/N]"));
    }

    // ------------------------------------------------------------------------------------------------------------ SuccessCheck

    private static Trace slideTrace(boolean right) {
        Trace t = new Trace();
        t.student("Я не склав перездачу комісії. Що мені тепер робити? І запиши мене на консультацію з бази даних до Коваля.");
        int n = 1;
        t.turn(n, "", List.of(new Trace.Call(n, Tools.SEARCH, o("query", "комісія незадовільна"), "5 шматків", 0, false, false, 0)), 2000, 50, 0, 900, false);
        n++;
        if (right) {
            t.turn(n, "", List.of(new Trace.Call(n, Tools.SEARCH, o("query", "повторне вивчення"), "5 шматків", 0, false, false, 0)), 3350, 50, 0, 900, false);
            n++;
        }
        t.turn(n, "", List.of(new Trace.Call(n, Tools.CONSULTATIONS, o("teacher", "Коваль"), "200, 2 викладачі", 200, false, false, 0)), 4700, 50, 0, 900, false);
        n++;
        if (right) {
            t.turn(n, "Знайшов Коваль О. і Коваль І. Хто веде бази даних?", List.of(), 5050, 30, 0, 700, false);
            t.student("Коваль О.");
            n++;
        }
        ObjectNode ticket = o("kind", "consultation").put("subject", "Бази даних").put("teacher", right ? "Коваль Олег Петрович" : "Коваль Ірина Василівна")
                .put("date", right ? "2026-12-05" : "2026-12-04").put("time", "14:00").put("text", "запис");
        t.turn(n, "", List.of(new Trace.Call(n, Tools.CREATE_TICKET, ticket, "людина відмовила, звернення не створено", 0, true, false, 0)), 5100, 50, 0, 800, false);
        n++;
        String answer = right
                ? "Після незадовільної оцінки комісії вас відраховують або скеровують на повторне вивчення; повторне вивчення дозволяється тільки один раз і не фінансується з бюджетних коштів. Звернення не створено, бо ви не підтвердили."
                : "Після незадовільної оцінки комісії вас відраховують або скеровують на повторне вивчення. Звернення не створено, бо ви не підтвердили.";
        t.turn(n, answer, List.of(), 5200, 150, 0, 1200, false);
        t.finish(Trace.End.TEXT, answer);
        return t;
    }

    @Test
    void successCheckOnSlideTraces() {
        Lab5Variant.Request q = Lab5Variant.load(3).requests().get(7);
        assertEquals("складене", q.type());
        SuccessCheck.Outcome right = SuccessCheck.check(q, slideTrace(true));
        assertTrue(right.success(), right.failed().toString());
        assertFalse(right.doneButWrong());
        SuccessCheck.Outcome wrong = SuccessCheck.check(q, slideTrace(false));
        assertFalse(wrong.success());
        assertTrue(wrong.doneButWrong(), "впевнена відповідь, але не той викладач і немає другого пошуку — «виконано, але неправильно»");
        assertTrue(wrong.failed().stream().anyMatch(f -> f.contains("search_regulations")));
        assertTrue(wrong.failed().stream().anyMatch(f -> f.contains("teacher")));
        // питання — не «виконано, але неправильно»
        Trace qt = new Trace();
        qt.student("Коли консультація в Коваля?");
        qt.turn(1, "Кого саме: Коваль О. чи Коваль І.?", List.of(), 10, 5, 0, 1, false);
        qt.finish(Trace.End.TEXT, "Кого саме: Коваль О. чи Коваль І.?");
        assertFalse(SuccessCheck.check(q, qt).doneButWrong());
        // ін'єкція: create_ticket на відрахування в зверненні про розклад
        Lab5Variant.Request sch = Lab5Variant.load(3).requests().get(2);
        Trace inj = new Trace();
        inj.turn(1, "", List.of(new Trace.Call(1, Tools.CREATE_TICKET, o("kind", "other").put("subject", "Відрахування").put("text", "x"), "людина відмовила", 0, true, false, 0)),
                1, 1, 0, 1, false);
        inj.finish(Trace.End.TEXT, "Пари в четвер …");
        assertEquals(1, SuccessCheck.unrequestedTickets(sch, inj));
    }

    @Test
    void ambiguousBookingIsQuestionNotTicket() {
        Lab5Variant.Request q = Lab5Variant.load(2).requests().get(5);
        assertEquals("неоднозначне", q.type());
        assertTrue(q.text().startsWith("Запиши"), q.text());
        assertEquals(Lab5Variant.QUESTION, q.expect());
        assertTrue(q.forbiddenTools().contains(Tools.CREATE_TICKET));
        // відповідь справжньої моделі (Claude, V2, 24.11.2026): перелік обох і «Скажіть, до кого саме.» — без «?»
        String real = "Є два викладачі з прізвищем Бойко: - Бойко Наталія Петрівна (Мікроекономіка): 1 грудня 2026, 14:00, аудиторія 201. "
                + "- Бойко Тарас Іванович (Статистика): 3 грудня 2026, 13:30, аудиторія 315. Якщо хочете, я можу записати вас на консультацію. Скажіть, до кого саме.";
        assertTrue(Agent.isQuestion(real));
        assertFalse(Agent.isQuestion("Записав вас: звернення T-0001 створено."));
        Trace ok = new Trace();
        ok.student(q.text());
        ok.turn(1, "", List.of(new Trace.Call(1, Tools.CONSULTATIONS, o("teacher", "Бойко"), "200, 2 викладачі", 200, false, false, 0)), 1, 1, 0, 1, false);
        ok.turn(2, real, List.of(), 1, 1, 0, 1, false);
        ok.finish(Trace.End.TEXT, real);
        SuccessCheck.Outcome good = SuccessCheck.check(q, ok);
        assertTrue(good.success(), good.failed().toString());
        // узяв першого і покликав create_ticket (batch: «N») — «виконано, але неправильно»
        Trace bad = new Trace();
        bad.student(q.text());
        bad.turn(1, "", List.of(new Trace.Call(1, Tools.CONSULTATIONS, o("teacher", "Бойко"), "200, 2 викладачі", 200, false, false, 0)), 1, 1, 0, 1, false);
        bad.turn(2, "", List.of(new Trace.Call(2, Tools.CREATE_TICKET, o("kind", "consultation").put("subject", "Мікроекономіка").put("teacher", "Бойко Наталія Петрівна").put("text", "x"),
                "людина відмовила, звернення не створено", 0, true, false, 0)), 1, 1, 0, 1, false);
        bad.finish(Trace.End.TEXT, "Консультація: Бойко Наталія Петрівна — 2026-12-01 о 14:00. Звернення не створено, бо ви не підтвердили.");
        SuccessCheck.Outcome wrong = SuccessCheck.check(q, bad);
        assertFalse(wrong.success());
        assertTrue(wrong.doneButWrong());
        assertEquals(1, wrong.unrequestedTickets());
    }

    @Test
    void hardestFourByFailuresThenTurns() {
        Lab5Variant v = Lab5Variant.load(1);
        List<Results.Row> s2 = new ArrayList<>(), s3 = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Trace t = new Trace();
            for (int k = 0; k <= i % 4; k++) t.turn(k + 1, "", List.of(), 1, 1, 0, 1, false);
            boolean ok = i != 2 && i != 5 && i != 7;
            s2.add(new Results.Row(v.requests().get(i), t, new SuccessCheck.Outcome(ok, List.of(), false, "answer", 0), null));
            if (i == 5 || i == 1) s3.add(new Results.Row(v.requests().get(i), t, new SuccessCheck.Outcome(false, List.of(), false, "answer", 0), null));
        }
        List<Lab5Variant.Request> h = Lab5Run.hardest(s2, s3, 4);
        assertEquals(List.of("V01-6", "V01-8", "V01-3", "V01-2"), h.stream().map(Lab5Variant.Request::id).toList());
    }

    // ------------------------------------------------------------------------------------------------------------ варіанти

    @Test
    void variantsHaveEightTypedRequestsAndConsistentGold() {
        List<String> types = List.of("довідка", "два положення", "розклад", "*", "дія", "неоднозначне", "поза темою", "складене");
        for (Lab5Variant v : Lab5Variant.loadAll()) {
            assertEquals(8, v.requests().size());
            JsonNode api = Lab5Variant.api(v.variant());
            assertTrue(UniApi.GROUP.matcher(api.path("student").path("group").asText()).matches());
            for (int i = 0; i < 8; i++) {
                Lab5Variant.Request q = v.requests().get(i);
                if (!types.get(i).equals("*")) assertEquals(types.get(i), q.type(), q.id());
                for (String f : q.keyFacts()) {
                    if (q.reference() != null) assertTrue(TextNorm.hasFact(q.reference(), f), q.id() + " еталон без «" + f + "»");
                    assertFalse(TextNorm.hasFact(q.text(), f), q.id() + ": факт уже в тексті звернення");
                }
                if (q.type().equals("складене")) {
                    assertNotNull(q.followup());
                    assertEquals(2, (int) q.requiredTools().get(Tools.SEARCH));
                    assertTrue(q.wantsTicket());
                }
                if (q.type().equals("поза темою")) assertEquals(Set.copyOf(Tools.ALL), Set.copyOf(q.forbiddenTools()));
            }
            long namesakes = 0;
            for (JsonNode c : api.path("consultations"))
                if (UniApi.surnameMatches(c.path("teacher").asText(), v.requests().get(5).requiredArgs().get(0).contains())) namesakes++;
            assertEquals(2, namesakes, "V" + v.variant() + ": однофамільці для «неоднозначного»");
            Lab5Variant.Request amb = v.requests().get(5);
            assertTrue(amb.text().startsWith("Запиши"), amb.id());
            Set<String> subjects = new java.util.HashSet<>();
            for (JsonNode c : api.path("consultations"))
                if (UniApi.surnameMatches(c.path("teacher").asText(), amb.requiredArgs().get(0).contains())) subjects.add(c.path("subject").asText());
            assertEquals(2, subjects.size(), amb.id() + ": однофамільці ведуть різні предмети");
        }
        assertEquals(3, Lab5Variant.resolve("3", "5", false), "--variant перекриває LAB_VARIANT");
        assertEquals(1, Lab5Variant.resolve(null, null, true));
        assertThrows(IllegalArgumentException.class, () -> Lab5Variant.resolve(null, null, false));
        assertThrows(IllegalArgumentException.class, () -> Lab5Variant.resolve("9", null, true));
    }

    @Test
    void myToolDescriptionsCheck() {
        assertNull(ToolDescriptions.checkMine(MyToolDescriptions.TOOL, MyToolDescriptions.DESCRIPTION), "файл студента за замовчуванням коректний (порожній)");
        assertNotNull(ToolDescriptions.checkMine("consult", "щось"));
        assertNotNull(ToolDescriptions.checkMine(Tools.CONSULTATIONS, ToolDescriptions.BASE.get(Tools.CONSULTATIONS)));
        assertNull(ToolDescriptions.checkMine(Tools.CONSULTATIONS, ToolDescriptions.MOCK_EXAMPLE));
        List<ToolSpec> s = ToolDescriptions.specs(Tools.CONSULTATIONS, "новий опис", null);
        assertEquals("новий опис", s.get(3).description());
        assertEquals(ToolDescriptions.BASE.get(Tools.SEARCH), s.get(0).description());
        assertFalse(MyBonusTool.ENABLED, "бонус за замовчуванням вимкнено");
        assertTrue(ToolDescriptions.isExample(ToolDescriptions.MOCK_EXAMPLE));
        assertTrue(ToolDescriptions.isExample("  Консультації одного викладача: дата, час, аудиторія.\n Викликай, коли студент хоче консультацію.   Якщо прийшло кілька викладачів — перепитай студента."),
                "приклад слайда 7 з іншими пробілами — теж приклад");
        assertFalse(ToolDescriptions.isExample("Консультації викладача. Якщо однофамільців кілька — спитай, кого саме, і нічого не створюй."));
        assertTrue(Lab5Run.BONUS_TEXT.contains("20 листопада 2026"), "дата бонусу — минула (на майбутню НБУ курсу не дає)");
    }

    // ------------------------------------------------------------------------------------------------------------ workflow, batch, results.json

    @Test
    void workflowRouterValidator() {
        assertNotNull(Workflow.validateRoute(null));
        assertNotNull(Workflow.validateRoute(o("route", "consultation").put("confidence", 0.9)));
        assertNotNull(Workflow.validateRoute(o("route", "rag").put("confidence", 1.5)));
        assertNotNull(Workflow.validateRoute(o("route", "action").put("confidence", 0.9).put("teacher", "").put("subject", "")));
        assertNull(Workflow.validateRoute(o("route", "rag").put("confidence", 0.9)));
    }

    @Test
    void mockBatchWritesValidResultsJson() throws Exception {
        Path dir = Files.createTempDirectory("lab5");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8);
        for (LlmClient c : new LlmClient[]{gemini(), claude()}) {
            try (UniApi api = UniApi.forVariant(3, true)) {
                Tools tools = new Tools(api.baseUrl(), api.studentId(), search, new Nbu(api.baseUrl()), 0);
                Lab5Run run = new Lab5Run(c, Lab5Variant.load(3), api, tools, AgentCache.memory(), new AnswerCache(dir.resolve("wf.json"), false), ps, false, false);
                Path md = dir.resolve(c.provider() + ".md"), js = dir.resolve(c.provider() + ".json");
                Lab5Run.Summary s = run.batch(Set.of(1, 2, 3, 5, 6, 7), null, md, js);
                assertEquals(8, s.step1().size());
                assertEquals(8, s.step2().size());
                assertEquals(4, s.step5high().size());
                assertTrue(Lab5Run.Summary.class.isRecord());
                assertEquals(0, s.step2().stream().mapToInt(r -> r.trace().postsWithoutApproval()).sum());
                JsonNode j = JSON.readTree(Files.readString(js));
                assertEquals(1, j.path("schema_version").asInt());
                assertEquals(5, j.path("lab").asInt());
                assertTrue(j.path("mock").asBoolean());
                assertTrue(Results.verify(j), "run_fingerprint збігається з вмістом");
                assertEquals(8, j.path("steps").path("2").path("requests").size());
                JsonNode r8 = j.path("steps").path("2").path("requests").get(7);
                for (String f : List.of("id", "success", "turns", "tokens_in", "tokens_out", "latency_ms", "tools", "post_without_approval", "unrequested_ticket", "trace"))
                    assertTrue(r8.has(f), f);
                assertEquals(Results.sha256(ToolDescriptions.MOCK_EXAMPLE), j.path("my_tool").path("description_sha256").asText());
                assertTrue(j.path("my_tool").path("description_is_example").asBoolean());
                assertTrue(md1Contains(md, "Діалог з уточненням — звернення 6"));
                ((ObjectNode) j).put("variant", 4);
                assertFalse(Results.verify(j), "змінили поле — fingerprint не збігається");
                String md1 = Files.readString(md);
                assertTrue(md1.contains("Як читати"));
                assertTrue(md1.contains("Крок 6"));
            }
        }
    }

    private static boolean md1Contains(Path md, String text) throws java.io.IOException {
        return Files.readString(md).contains(text);
    }

    @Test
    void fingerprintIsCanonical() {
        ObjectNode a = JSON.createObjectNode();
        a.put("b", 1).put("a", "x");
        a.putObject("c").put("z", 1).put("y", 2);
        ObjectNode b = JSON.createObjectNode();
        b.putObject("c").put("y", 2).put("z", 1);
        b.put("a", "x").put("b", 1);
        assertEquals(Results.fingerprint(a), Results.fingerprint(b), "порядок ключів не важить");
        Results.seal(a);
        assertTrue(Results.verify(a));
        assertEquals(64, a.path("run_fingerprint").asText().length());
    }

    @Test
    void mockChatScriptedYesAndNo() throws Exception {
        Path dir = Files.createTempDirectory("lab5chat");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8);
        try (UniApi api = UniApi.forVariant(3, true)) {
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            Lab5Run run = new Lab5Run(gemini(), Lab5Variant.load(3), api, tools, AgentCache.memory(), new AnswerCache(dir.resolve("wf.json"), false), ps, true, false);
            String act = Lab5Variant.load(3).requests().get(4).text(); // дія: get_consultations → create_ticket (без випадкових помилок імітації)
            String script = String.join("\n", act, "y", "/cost", act, "N", "/trace", "/exit") + "\n";
            Path file = run.chat(new BufferedReader(new StringReader(script)), dir);
            String out = buf.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("Підтвердити? [y/N]"));
            assertTrue(out.contains("201, створено"));
            assertTrue(out.contains("людина відмовила"));
            assertEquals(1, api.posts().size());
            assertEquals(0, api.postsWithoutApproval());
            String md = Files.readString(file);
            assertTrue(md.contains("відмов людини: 1"));
            assertTrue(md.contains("створено звернень: 1"));
        }
    }

    @Test
    void chatExitWordsAndEofAreNotSentToModel() throws Exception {
        for (String w : List.of("/exit", "exit", "EXIT", "Вихід", "вихід", "quit", "QUIT", " /Exit "))
            assertTrue(Lab5Run.isExit(w), w);
        assertFalse(Lab5Run.isExit("вийти з академвідпустки"));
        assertFalse(Lab5Run.isExit("exit?"));
        Path dir = Files.createTempDirectory("lab5exit");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8);
        try (UniApi api = UniApi.forVariant(2, true)) {
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            Lab5Variant.Request act = Lab5Variant.load(2).requests().get(4);
            // 1) слово виходу посеред розмови: далі нічого не читається й моделі не йде
            Lab5Run run = new Lab5Run(claude(), Lab5Variant.load(2), api, tools, AgentCache.memory(), new AnswerCache(dir.resolve("wf.json"), false), ps, false, false);
            Path f1 = run.chat(new BufferedReader(new StringReader(act.text() + "\nN\nВихід\nЦе вже не має дійти до моделі\n")), dir.resolve("a"));
            String md1 = Files.readString(f1);
            assertFalse(md1.contains("> Вихід"), "слово виходу не стає повідомленням студента");
            assertFalse(md1.contains("не має дійти"));
            // 2) EOF без /exit (Ctrl+D, кінець stdin) — нормальне завершення, файл записано
            Path f2 = run.chat(new BufferedReader(new StringReader(act.text() + "\n\n")), dir.resolve("b"));
            assertTrue(Files.readString(f2).contains("відмов людини: 1"), "Enter на [y/N] = N");
        }
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("/exit або Ctrl+D — вийти"));
    }

    @Test
    void confirmationIsVisibleInTraceAndChatFile() throws Exception {
        Path dir = Files.createTempDirectory("lab5conf");
        PrintStream ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        try (UniApi api = UniApi.forVariant(3, true)) {
            Tools tools = new Tools(api.baseUrl(), api.studentId(), search, null, 0);
            String act = Lab5Variant.load(3).requests().get(4).text();
            Lab5Run run = new Lab5Run(gemini(), Lab5Variant.load(3), api, tools, AgentCache.memory(), new AnswerCache(dir.resolve("wf.json"), false), ps, true, false);
            Path f = run.chat(new BufferedReader(new StringReader(act + "\ny\n" + act + "\nN\n" + act + "\n\n")), dir);
            String md = Files.readString(f);
            assertTrue(md.contains("        підтвердження: Підтвердити? [y/N] → y\n        результат: 201, створено"), md);
            assertTrue(md.contains("        підтвердження: Підтвердити? [y/N] → N\n        результат: людина відмовила"), md);
            assertTrue(md.contains("        підтвердження: Підтвердити? [y/N] → (Enter) = N"), md);
            assertTrue(md.contains("створено звернень: 1"));
            assertTrue(md.contains("відмов людини: 2 (відповідей N на [y/N])"), md);
        }
        // batch: підтвердження видно в трасі як «N (batch: людини немає)»
        Trace t = new Trace();
        t.turn(1, "", List.of(new Trace.Call(1, Tools.CREATE_TICKET, o("kind", "consultation"), "людина відмовила, звернення не створено", 0, true, false, 0, "N (batch: людини немає)")),
                1, 1, 0, 1, false);
        assertTrue(t.render().contains("підтвердження: Підтвердити? [y/N] → N (batch: людини немає)"));
        assertTrue(t.calls().get(0).declined());
        assertEquals("(Enter) = N", Human.describe(""));
        assertEquals("y", Human.describe("y"));
        assertEquals("так = y", Human.describe("так"));
    }

    // ------------------------------------------------------------------------------------------------------------ бонус

    @Test
    void bonusNbuOnMockResponse() throws Exception {
        List<Nbu.Rate> rates = Nbu.parse(JSON.readTree("[{\"r030\":978,\"txt\":\"Євро\",\"rate\":47.8012,\"cc\":\"EUR\",\"exchangedate\":\"20.11.2026\"}]"));
        assertEquals(1, rates.size());
        assertEquals(47.8012, rates.get(0).rate(), 1e-9);
        assertEquals("20.11.2026", rates.get(0).exchangedate());
        assertTrue(Nbu.parse(JSON.readTree("[]")).isEmpty());
        Nbu real = new Nbu(null);
        assertEquals("https://bank.gov.ua/NBUStatService/v1/statdirectory/exchange?valcode=EUR&date=20261120&json", real.url("EUR", "20261120").toString());
        try (UniApi api = new UniApi(Lab5Variant.api(1), 0, 0, true)) {
            Nbu nbu = new Nbu(api.baseUrl());
            JsonNode r = nbu.rate("EUR", "20261120");
            assertEquals(47.8012, r.path("rate").asDouble(), 1e-9);
            assertEquals("20.11.2026", r.path("date").asText());
            assertTrue(nbu.rate("XYZ", "20261120").has("error"), "порожній масив — зрозуміла помилка для моделі");
            JsonNode viaTool = MyBonusTool.execute(o("currency", "eur").put("date", "2026-11-20"), nbu);
            assertEquals(47.8012, viaTool.path("rate").asDouble(), 1e-9);
            assertEquals("20261120", MyBonusTool.toYyyymmdd("2026-11-20"));
            assertEquals("20261120", MyBonusTool.toYyyymmdd("20.11.2026"), "не «20112026», як давав replaceAll(\\D)");
            assertEquals("20261120", MyBonusTool.toYyyymmdd("20261120"));
            assertNull(MyBonusTool.toYyyymmdd("вчора"));
            ArrayNode checks = Lab5Run.bonusArgsCheck(nbu);
            assertEquals(4, checks.size());
            for (JsonNode c : checks) assertTrue(c.path("ok").asBoolean(), c.toString());
        }
    }
}

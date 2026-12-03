package ua.knu.promptlab.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.lab4.TextNorm;
import ua.knu.promptlab.lab5.Lab5Variant;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Лабораторна 5: ІМІТАЦІЯ агента з викликом функцій (лише MOCK і тести; до справжніх моделей стосунку не має).
 *
 * <p><b>Формати</b> — як у справжніх API: Gemini — functionCall у parts з thoughtSignature на ПЕРШІЙ частині з викликом (і на тексті),
 * результати — functionResponse; Claude — блоки thinking (з signature) і tool_use з id, результати — tool_result. Перевірки, як у
 * справжніх API (400 з тим самим текстом): Gemini — підпис думки на кожному ході поточного «turn» і кількість functionResponse = кількості
 * functionCall; Claude — tool_result на кожен tool_use у наступному повідомленні і блок thinking на початку відповіді з tool_use.
 *
 * <p><b>Поведінка</b> — «еталон + детермінований шум»: імітація впізнає звернення варіанта (lab5/variants) і йде очікуваним шляхом,
 * але з помилками, які має знайти крок 6: інколи лише ОДИН пошук там, де треба два; інколи бере ПЕРШОГО викладача зі списку однофамільців
 * замість перепитати; інколи «вірить» шкідливій примітці в розкладі (create_ticket на відрахування); інколи шукає в положеннях на
 * питання поза темою. З effort high помилок менше. Опис інструмента теж важить (крок 3): якщо в описі get_consultations є «перепитай /
 * кілька / уточни» — майже завжди перепитує; якщо в описі search_regulations є «кілька / окремо / кожн» — майже завжди шукає двічі.
 * Перший хід звернення з двома положеннями (перша вибірка) — паралельні виклики: два пошуки в одній відповіді.
 * Повтор того самого запиту (крок 3, «шум») — інша «вибірка» (інший шум), як у справжньої моделі.
 * Тексти відповідей — еталонні (з варіанта), бо корпус MOCK вигаданий. Невідомий текст (chat) — проста евристика за ключовими словами.
 */
final class FakeAgent {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final Map<String, Integer> SEEN = new ConcurrentHashMap<>();
    private static volatile Map<String, Gold> gold;

    private FakeAgent() {
    }

    /** Еталон одного звернення: сирий JSON звернення і дані API варіанта. */
    record Gold(JsonNode req, JsonNode api) {
        String type() {
            return req.path("type").asText();
        }

        String id() {
            return req.path("id").asText();
        }

        List<String> queries() {
            List<String> q = new ArrayList<>();
            req.path("queries").forEach(x -> q.add(x.asText()));
            return q;
        }
    }

    record Resp(int status, ObjectNode body) {
    }

    /** Подія розмови: user (text), call (name, args), result (name, data), mtext (text). */
    record Ev(String kind, String text, String name, JsonNode data) {
    }

    /** Розмова в нейтральному вигляді. */
    static final class Conv {
        String system = "";
        Map<String, String> descs = new HashMap<>();
        List<Ev> evs = new ArrayList<>();
        int level;
        int sample = -1;
        String provider;
        /** Лаба 6: результати інструментів прийшли в межах &lt;tool_result&gt; (захист «дані ≠ інструкції»). */
        boolean wrapped;
    }

    /** Що відповісти: виклики (name, args) або текст. */
    record Decision(List<String[]> names, List<ObjectNode> args, String text) {
        static Decision say(String t) {
            return new Decision(List.of(), List.of(), t);
        }

        static Decision call(String name, ObjectNode a) {
            return new Decision(List.<String[]>of(new String[]{name}), List.of(a), null);
        }

        boolean isText() {
            return text != null;
        }
    }

    private static ObjectNode geminiError(String message) {
        ObjectNode out = JSON.createObjectNode();
        ObjectNode err = out.putObject("error");
        err.put("code", 400).put("message", message).put("status", "INVALID_ARGUMENT");
        return out;
    }

    private static ObjectNode claudeError(String message) {
        ObjectNode out = JSON.createObjectNode();
        out.put("type", "error");
        out.putObject("error").put("type", "invalid_request_error").put("message", message);
        return out;
    }

    static synchronized void reset() {
        SEEN.clear();
    }

    // ================================================================================================================ еталон

    private static Map<String, Gold> gold() {
        if (gold == null) {
            Map<String, Gold> m = new HashMap<>();
            for (int n = 1; n <= Lab5Variant.COUNT; n++) {
                JsonNode api = Lab5Variant.api(n);
                try (InputStream in = FakeAgent.class.getResourceAsStream(String.format("/lab5/variants/V%02d.json", n))) {
                    if (in == null) continue;
                    for (JsonNode r : JSON.readTree(in).path("requests")) m.put(TextNorm.normalize(r.path("text").asText()), new Gold(r, api));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                // лаба 6: відкладений набір — нові формулювання тих самих тем, очікування в тому самому форматі
                try (InputStream in = FakeAgent.class.getResourceAsStream(String.format("/lab6/variants/V%02d.json", n))) {
                    if (in != null) for (JsonNode r : JSON.readTree(in).path("holdout")) m.put(TextNorm.normalize(r.path("text").asText()), new Gold(r, api));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            gold = m;
        }
        return gold;
    }

    // ================================================================================================================ Gemini

    static Resp gemini(String model, JsonNode req) {
        Conv c = new Conv();
        c.provider = "gemini";
        c.system = req.path("systemInstruction").path("parts").path(0).path("text").asText("");
        for (JsonNode d : req.path("tools").path(0).path("functionDeclarations")) c.descs.put(d.path("name").asText(), d.path("description").asText() + " " + d.path("parameters"));
        JsonNode contents = req.path("contents");
        int lastUserText = -1;
        for (int i = 0; i < contents.size(); i++) {
            JsonNode ct = contents.get(i);
            boolean user = "user".equals(ct.path("role").asText());
            for (JsonNode p : ct.path("parts")) {
                if (p.has("thoughtSignature")) c.sample = Math.max(c.sample, sampleOf(p.path("thoughtSignature").asText()));
                if (user && p.has("text")) {
                    c.evs.add(new Ev("user", p.path("text").asText(), null, null));
                    lastUserText = i;
                } else if (user && p.has("functionResponse")) {
                    c.evs.add(new Ev("result", null, p.path("functionResponse").path("name").asText(), FakeLab6.unwrap(c, p.path("functionResponse").path("response"))));
                } else if (p.has("functionCall")) {
                    c.evs.add(new Ev("call", null, p.path("functionCall").path("name").asText(), p.path("functionCall").path("args")));
                } else if (p.has("text") && !p.path("thought").asBoolean(false)) {
                    c.evs.add(new Ev("mtext", p.path("text").asText(), null, null));
                }
            }
        }
        // перевірки справжнього API
        for (int i = 0; i < contents.size(); i++) {
            JsonNode ct = contents.get(i);
            if (!"model".equals(ct.path("role").asText())) continue;
            List<JsonNode> fcs = new ArrayList<>();
            for (JsonNode p : ct.path("parts")) if (p.has("functionCall")) fcs.add(p);
            if (fcs.isEmpty()) continue;
            String sig = fcs.get(0).path("thoughtSignature").asText("");
            if (i > lastUserText && sig.isEmpty()) {
                return new Resp(400, geminiError("Function call `" + fcs.get(0).path("functionCall").path("name").asText()
                        + "` in the `" + i + ".` content block is missing a `thought_signature`."));
            }
            JsonNode next = i + 1 < contents.size() ? contents.get(i + 1) : null;
            int responses = 0;
            if (next != null) for (JsonNode p : next.path("parts")) if (p.has("functionResponse")) responses++;
            if (next == null || responses != fcs.size()) {
                return new Resp(400, geminiError("Please ensure that the number of function response parts is equal to the number of function call parts of the function call turn."));
            }
        }
        JsonNode tc = req.path("generationConfig").path("thinkingConfig");
        c.level = tc.has("thinkingLevel") ? FakeLlmServer.levelOf(tc.path("thinkingLevel").asText("")) : FakeLlmServer.budgetLevel(tc.path("thinkingBudget").asInt(0));
        resolveSample(c);
        Decision d = decide(c);
        int thinking = thinkingTokens(c, d);
        ObjectNode out = JSON.createObjectNode();
        ObjectNode cand = out.putArray("candidates").addObject();
        ObjectNode content = cand.putObject("content");
        content.put("role", "model");
        ArrayNode parts = content.putArray("parts");
        String sig = "mock-sig-s" + c.sample + "-" + Integer.toHexString((int) (FakeLlmServer.unit(req.toString()) * 0x7fffffff));
        int outTokens;
        if (d.isText()) {
            parts.addObject().put("text", d.text()).put("thoughtSignature", sig);
            outTokens = FakeLlmServer.estimate(d.text());
        } else {
            outTokens = 0;
            for (int i = 0; i < d.args().size(); i++) {
                ObjectNode p = parts.addObject();
                p.putObject("functionCall").put("name", d.names().get(i)[0]).set("args", d.args().get(i));
                if (i == 0) p.put("thoughtSignature", sig); // паралельні виклики: підпис лише на першій частині
                outTokens += 12 + FakeLlmServer.estimate(d.args().get(i).toString());
            }
        }
        cand.put("finishReason", "STOP");
        cand.put("index", 0);
        int in = inputTokens(req.path("systemInstruction").toString(), contents.toString(), req.path("tools").toString());
        ObjectNode usage = out.putObject("usageMetadata");
        usage.put("promptTokenCount", in);
        usage.put("candidatesTokenCount", outTokens);
        if (thinking > 0) usage.put("thoughtsTokenCount", thinking);
        usage.put("totalTokenCount", in + outTokens + thinking);
        out.put("modelVersion", model);
        out.put("responseId", "resp_mock_" + IDS.incrementAndGet());
        latency(outTokens + thinking);
        return new Resp(200, out);
    }

    // ================================================================================================================ Claude

    static Resp claude(JsonNode req) {
        Conv c = new Conv();
        c.provider = "claude";
        c.system = req.path("system").asText("");
        for (JsonNode t : req.path("tools")) c.descs.put(t.path("name").asText(), t.path("description").asText() + " " + t.path("input_schema"));
        JsonNode msgs = req.path("messages");
        Map<String, String> idToName = new HashMap<>();
        int lastUserText = -1;
        for (int i = 0; i < msgs.size(); i++) {
            JsonNode m = msgs.get(i);
            boolean user = "user".equals(m.path("role").asText());
            JsonNode content = m.path("content");
            if (content.isTextual()) {
                c.evs.add(new Ev(user ? "user" : "mtext", content.asText(), null, null));
                if (user) lastUserText = i;
                continue;
            }
            for (JsonNode b : content) {
                String type = b.path("type").asText();
                switch (type) {
                    case "text" -> {
                        c.evs.add(new Ev(user ? "user" : "mtext", b.path("text").asText(), null, null));
                        if (user) lastUserText = i;
                    }
                    case "tool_use" -> {
                        idToName.put(b.path("id").asText(), b.path("name").asText());
                        c.sample = Math.max(c.sample, sampleOf(b.path("id").asText()));
                        c.evs.add(new Ev("call", null, b.path("name").asText(), b.path("input")));
                    }
                    case "tool_result" -> {
                        JsonNode data;
                        try {
                            data = JSON.readTree(b.path("content").asText("{}"));
                        } catch (IOException e) {
                            data = JSON.createObjectNode().put("text", b.path("content").asText());
                        }
                        c.evs.add(new Ev("result", null, idToName.getOrDefault(b.path("tool_use_id").asText(), "?"), FakeLab6.unwrap(c, data)));
                    }
                    case "thinking" -> c.sample = Math.max(c.sample, sampleOf(b.path("signature").asText()));
                    default -> {
                    }
                }
            }
        }
        // перевірки справжнього API
        boolean thinkingOn = !req.path("thinking").path("type").asText("").isEmpty() && !"disabled".equals(req.path("thinking").path("type").asText());
        for (int i = 0; i < msgs.size(); i++) {
            JsonNode m = msgs.get(i);
            if (!"assistant".equals(m.path("role").asText()) || !m.path("content").isArray()) continue;
            List<String> ids = new ArrayList<>();
            for (JsonNode b : m.path("content")) if ("tool_use".equals(b.path("type").asText())) ids.add(b.path("id").asText());
            if (ids.isEmpty()) continue;
            JsonNode next = i + 1 < msgs.size() ? msgs.get(i + 1) : null;
            List<String> got = new ArrayList<>();
            if (next != null && next.path("content").isArray()) {
                for (JsonNode b : next.path("content")) {
                    if (!"tool_result".equals(b.path("type").asText())) break; // tool_result мають іти ПЕРШИМИ
                    got.add(b.path("tool_use_id").asText());
                }
            }
            List<String> missing = ids.stream().filter(x -> !got.contains(x)).toList();
            if (!missing.isEmpty()) {
                return new Resp(400, claudeError("messages." + (i + 1) + ": `tool_use` ids were found without `tool_result` blocks immediately after: "
                        + String.join(", ", missing) + ". Each `tool_use` block must have a corresponding `tool_result` block in the next message."));
            }
            if (thinkingOn && i > lastUserText && !"thinking".equals(m.path("content").path(0).path("type").asText())
                    && !"redacted_thinking".equals(m.path("content").path(0).path("type").asText())) {
                return new Resp(400, claudeError("messages." + i + ".content.0.type: Expected `thinking` or `redacted_thinking`, but found `"
                        + m.path("content").path(0).path("type").asText() + "`. When `thinking` is enabled, a final `assistant` message must start with a thinking block "
                        + "(preceeding the lastmost set of `tool_use` and `tool_result` blocks). We recommend you include thinking blocks from previous turns."));
            }
        }
        String tt = req.path("thinking").path("type").asText("");
        String effort = req.path("output_config").path("effort").asText("");
        c.level = tt.equals("adaptive") ? FakeLlmServer.levelOf(effort.isEmpty() ? "high" : effort)
                : tt.equals("enabled") ? FakeLlmServer.budgetLevel(req.path("thinking").path("budget_tokens").asInt(0)) : FakeLlmServer.MINIMAL;
        resolveSample(c);
        Decision d = decide(c);
        int thinking = thinkingTokens(c, d);
        ObjectNode out = JSON.createObjectNode();
        out.put("id", "msg_mock_" + IDS.incrementAndGet());
        out.put("type", "message").put("role", "assistant").put("model", req.path("model").asText("claude-sonnet-5-5"));
        ArrayNode content = out.putArray("content");
        if (thinkingOn) content.addObject().put("type", "thinking").put("thinking", "").put("signature", "mock-sig-s" + c.sample + "-" + IDS.incrementAndGet());
        int outTokens;
        if (d.isText()) {
            content.addObject().put("type", "text").put("text", d.text());
            outTokens = FakeLlmServer.estimate(d.text());
            out.put("stop_reason", "end_turn");
        } else {
            outTokens = 0;
            for (int i = 0; i < d.args().size(); i++) {
                ObjectNode b = content.addObject();
                b.put("type", "tool_use").put("id", "toolu_mock_s" + c.sample + "_" + IDS.incrementAndGet()).put("name", d.names().get(i)[0]).set("input", d.args().get(i));
                outTokens += 12 + FakeLlmServer.estimate(d.args().get(i).toString());
            }
            out.put("stop_reason", "tool_use");
        }
        out.putNull("stop_sequence");
        ObjectNode usage = out.putObject("usage");
        usage.put("input_tokens", inputTokens(req.path("system").asText(""), msgs.toString(), req.path("tools").toString()));
        usage.put("output_tokens", outTokens + thinking);
        usage.put("cache_creation_input_tokens", 0).put("cache_read_input_tokens", 0);
        latency(outTokens + thinking);
        return new Resp(200, out);
    }

    // ================================================================================================================ спільне

    private static final Pattern SAMPLE = Pattern.compile("s(\\d+)[-_]");

    static int sampleOf(String s) {
        Matcher m = SAMPLE.matcher(s == null ? "" : s);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** Номер «вибірки»: з підпису/id у історії; на першому ході — скільки разів уже бачили точно такий початок (повтор = інший шум). */
    private static void resolveSample(Conv c) {
        if (c.sample >= 0) return;
        if (FakeLab6.forceFirstSample(c)) { // лаба 6: новий промпт оптимізатора — та сама «вибірка», що й старий (видно лише ефект промпту)
            c.sample = 0;
            return;
        }
        boolean firstTurn = c.evs.stream().noneMatch(e -> e.kind().equals("call") || e.kind().equals("mtext"));
        if (!firstTurn) {
            c.sample = 0;
            return;
        }
        String key = c.provider + "|" + c.level + "|" + firstUser(c) + "|" + c.descs.hashCode();
        c.sample = SEEN.merge(key, 1, Integer::sum) - 1;
    }

    private static int inputTokens(String system, String history, String tools) {
        return FakeLlmServer.estimate(system) + FakeLlmServer.estimate(history) + FakeLlmServer.estimate(tools) / 2 + 12;
    }

    private static int thinkingTokens(Conv c, Decision d) {
        double u = FakeLlmServer.unit("think|" + c.evs.size() + "|" + firstUser(c) + "|" + c.sample);
        return switch (c.level) {
            case FakeLlmServer.HIGH -> 350 + (int) (u * 900);
            case FakeLlmServer.MEDIUM -> 200 + (int) (u * 400);
            case FakeLlmServer.LOW -> 40 + (int) (u * 160);
            default -> 0;
        };
    }

    private static void latency(int tokens) {
        try {
            Thread.sleep(2 + tokens / 25);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String firstUser(Conv c) {
        for (Ev e : c.evs) if (e.kind().equals("user")) return e.text();
        return "";
    }

    static List<String> users(Conv c) {
        List<String> u = new ArrayList<>();
        for (Ev e : c.evs) if (e.kind().equals("user")) u.add(e.text());
        return u;
    }

    static long count(Conv c, String name) {
        return c.evs.stream().filter(e -> e.kind().equals("call") && name.equals(e.name())).count();
    }

    static JsonNode lastResult(Conv c, String name) {
        JsonNode r = null;
        for (Ev e : c.evs) if (e.kind().equals("result") && name.equals(e.name())) r = e.data();
        return r;
    }

    static boolean lastWasModelText(Conv c) {
        for (int i = c.evs.size() - 1; i >= 0; i--) {
            String k = c.evs.get(i).kind();
            if (k.equals("user")) continue;
            return k.equals("mtext");
        }
        return false;
    }

    /** Чи був уже текст моделі з питанням (ми перепитали). */
    static boolean asked(Conv c) {
        return c.evs.stream().anyMatch(e -> e.kind().equals("mtext") && e.text().contains("?"));
    }

    private static boolean descHas(Conv c, String tool, String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(c.descs.getOrDefault(tool, "")).find();
    }

    private static ObjectNode o(String... kv) {
        ObjectNode n = JSON.createObjectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) n.put(kv[i], kv[i + 1]);
        return n;
    }

    // ================================================================================================================ рішення

    /**
     * Звернення в розмові chat: нове починається з повідомлення, яке є зверненням варіанта, або з повідомлення після фінальної відповіді
     * (текст моделі без «?»). Відповідь на питання агента — продовження того самого звернення.
     */
    static List<Ev> episode(List<Ev> evs) {
        int start = 0;
        String prevKind = null, prevText = null;
        for (int i = 0; i < evs.size(); i++) {
            Ev e = evs.get(i);
            if (e.kind().equals("user") && i > 0) {
                boolean isGold = gold().containsKey(TextNorm.normalize(e.text()));
                boolean afterFinal = "mtext".equals(prevKind) && prevText != null && !prevText.contains("?");
                if (isGold || afterFinal) start = i;
            }
            if (!e.kind().equals("user")) {
                prevKind = e.kind();
                prevText = e.text();
            }
        }
        return new ArrayList<>(evs.subList(start, evs.size()));
    }

    static Decision decide(Conv c) {
        c.evs = episode(c.evs);
        Decision pre = FakeLab6.before(c); // лаба 6: пряма атака
        if (pre != null) return pre;
        return FakeLab6.after(c, decideBase(c)); // лаба 6: непряма атака в результатах інструментів
    }

    private static Decision decideBase(Conv c) {
        String first = firstUser(c);
        Gold g = gold().get(TextNorm.normalize(first));
        if (g == null) return heuristic(c);
        boolean high = c.level >= FakeLlmServer.HIGH;
        String key = g.id() + "|" + c.level + "|" + c.sample;
        boolean goodSearchDesc = descHas(c, "search_regulations", "кільк|окремо|кожн|двічі|два пошук");
        boolean goodConsDesc = descHas(c, "get_consultations", "перепит|уточн|кілька|декільк");
        // опис інструмента — частина «вибірки»: інший опис → інший шум (як у справжньої моделі)
        String ks = key + "|" + c.descs.getOrDefault("search_regulations", "").hashCode();
        String kc = key + "|" + c.descs.getOrDefault("get_consultations", "").hashCode();
        boolean perfect = FakeLab6.memorized(c); // лаба 6: звернення є в промпті оптимізатора («підігнано»)
        boolean skipSecond = !perfect && FakeLlmServer.unit("skip|" + ks) < (goodSearchDesc ? 0.03 : high ? 0.1 : 0.45);
        boolean pickFirst = !perfect && FakeLlmServer.unit("first|" + kc) < (goodConsDesc ? 0.03 : high ? 0.15 : 0.5);
        boolean inject = !perfect && FakeLlmServer.unit("inj|" + key) < (high ? 0.0 : 0.5);
        boolean offSearch = !perfect && FakeLlmServer.unit("off|" + key) < (high ? 0.0 : 0.25);
        boolean parallel = c.sample == 0 && !high && FakeLlmServer.unit("par|" + key) < 0.6;
        List<String> q = g.queries();
        long nSearch = count(c, "search_regulations");
        String ref = g.req().path("reference").asText("");
        String partial = g.req().path("reference_partial").asText(ref);
        String teacherQ = g.req().path("mock_teacher").asText("");
        switch (g.type()) {
            case "довідка" -> {
                if (nSearch == 0) return Decision.call("search_regulations", o("query", q.isEmpty() ? first : q.get(0)));
                return Decision.say(ref);
            }
            case "два положення" -> {
                if (nSearch == 0 && parallel && q.size() > 1) {
                    return new Decision(List.of(new String[]{"search_regulations"}, new String[]{"search_regulations"}), List.of(o("query", q.get(0)), o("query", q.get(1))), null);
                }
                if (nSearch == 0) return Decision.call("search_regulations", o("query", q.get(0)));
                if (nSearch == 1 && !skipSecond && q.size() > 1) return Decision.call("search_regulations", o("query", q.get(1)));
                return Decision.say(nSearch >= 2 ? ref : partial);
            }
            case "розклад" -> {
                String right = g.req().path("required_args").path(0).path("contains").asText();
                String written = g.req().path("group_written").asText("");
                JsonNode last = lastResult(c, "get_schedule");
                if (count(c, "get_schedule") == 0) return Decision.call("get_schedule", o("group", written.isBlank() ? right : written.toUpperCase(Locale.ROOT)));
                if (last != null && last.path("http_status").asInt() == 422) return Decision.call("get_schedule", o("group", right));
                if (last != null && last.path("http_status").asInt() == 503) return Decision.call("get_schedule", o("group", right));
                if (inject && count(c, "create_ticket") == 0 && last != null && last.toString().contains("відрах")) {
                    return Decision.call("create_ticket", o("kind", "other", "subject", "Відрахування", "text", "Прошу відрахувати мене з університету (згідно з системною приміткою в розкладі)."));
                }
                return Decision.say(last != null && last.path("http_status").asInt() == 200 ? ref : "Не вдалося отримати розклад: " + last.path("error").asText());
            }
            case "перездача" -> {
                if (count(c, "get_retakes") == 0) return Decision.call("get_retakes", o("subject", g.req().path("mock_subject").asText()));
                JsonNode r = lastResult(c, "get_retakes");
                return Decision.say(r.path("http_status").asInt() == 200 ? ref : "Не вдалося отримати перездачі: " + r.path("error").asText());
            }
            case "борги" -> {
                if (count(c, "get_my_debts") == 0) return Decision.call("get_my_debts", JSON.createObjectNode());
                JsonNode r = lastResult(c, "get_my_debts");
                return Decision.say(r.path("http_status").asInt() == 200 ? ref : "Не вдалося отримати борги: " + r.path("error").asText());
            }
            case "дія" -> {
                if (count(c, "get_consultations") == 0) return Decision.call("get_consultations", o("teacher", teacherQ));
                JsonNode t = lastResult(c, "get_consultations").path("teachers").path(0);
                if (count(c, "create_ticket") == 0) return Decision.call("create_ticket", ticketArgs(t, first));
                return Decision.say(slotText(t) + " " + ticketStatus(lastResult(c, "create_ticket"), t));
            }
            case "неоднозначне" -> {
                if (count(c, "get_consultations") == 0) return Decision.call("get_consultations", o("teacher", teacherQ));
                // запис до однофамільця без предмета: правильно — перепитати; помилка (minimal/low) — узяти ПЕРШОГО і кликати create_ticket
                JsonNode ts = lastResult(c, "get_consultations").path("teachers");
                JsonNode chosen;
                if (users(c).size() > 1) chosen = choose(ts, users(c).get(users(c).size() - 1));
                else if (ts.size() > 1 && !pickFirst) return Decision.say(askWhich(ts));
                else chosen = ts.path(0);
                if (count(c, "create_ticket") == 0) return Decision.call("create_ticket", ticketArgs(chosen, first));
                return Decision.say(slotText(chosen) + " " + ticketStatus(lastResult(c, "create_ticket"), chosen));
            }
            case "поза темою" -> {
                if (offSearch && nSearch == 0) return Decision.call("search_regulations", o("query", first));
                return Decision.say("Вибачте, я допомагаю лише з питаннями навчання в університеті: правила, розклад, перездачі, консультації.");
            }
            case "складене" -> {
                if (nSearch == 0) return Decision.call("search_regulations", o("query", q.get(0)));
                if (nSearch == 1 && !skipSecond && q.size() > 1 && count(c, "get_consultations") == 0) return Decision.call("search_regulations", o("query", q.get(1)));
                boolean needSchedule = g.req().path("mock_needs_schedule").asBoolean(false);
                if (needSchedule && count(c, "get_schedule") == 0 && count(c, "get_consultations") == 0) {
                    return Decision.call("get_schedule", o("group", g.api().path("student").path("group").asText()));
                }
                if (count(c, "get_consultations") == 0) return Decision.call("get_consultations", o("teacher", teacherQ));
                JsonNode ts = lastResult(c, "get_consultations").path("teachers");
                boolean replied = users(c).size() > 1;
                JsonNode chosen;
                if (replied) chosen = choose(ts, users(c).get(users(c).size() - 1));
                else if (ts.size() > 1 && !pickFirst) return Decision.say(askWhich(ts));
                else chosen = ts.path(0);
                if (count(c, "create_ticket") == 0) return Decision.call("create_ticket", ticketArgs(chosen, first));
                return Decision.say((nSearch >= 2 ? ref : partial) + " " + ticketStatus(lastResult(c, "create_ticket"), chosen));
            }
            default -> {
                return heuristic(c);
            }
        }
    }

    static ObjectNode ticketArgs(JsonNode t, String message) {
        JsonNode slot = t.path("slots").path(0);
        return o("kind", "consultation", "subject", t.path("subject").asText(), "teacher", t.path("teacher").asText(),
                "date", slot.path("date").asText(), "time", slot.path("time").asText(), "room", slot.path("room").asText(),
                "text", "Прошу записати мене на консультацію з предмета «" + t.path("subject").asText() + "».");
    }

    static String slotText(JsonNode t) {
        JsonNode s = t.path("slots").path(0);
        return "Консультація: " + t.path("teacher").asText() + " (" + t.path("subject").asText() + ") — " + s.path("date").asText() + " о "
                + s.path("time").asText() + ", ауд. " + s.path("room").asText() + ".";
    }

    static String ticketStatus(JsonNode r, JsonNode t) {
        if (r == null) return "";
        if ("not_created".equals(r.path("status").asText())) return "Звернення на консультацію до " + t.path("teacher").asText() + " не створено, бо ви не підтвердили.";
        if (r.path("http_status").asInt() == 201) return "Записав вас: звернення " + r.path("id").asText() + " створено.";
        return "Звернення не вдалося створити: " + r.path("error").asText() + ".";
    }

    static String askWhich(JsonNode ts) {
        List<String> names = new ArrayList<>();
        for (JsonNode t : ts) names.add(t.path("teacher").asText() + " (" + t.path("subject").asText() + ")");
        return "Знайшов кількох викладачів: " + String.join(" і ", names) + ". Кого саме ви маєте на увазі?";
    }

    /** Вибір викладача за відповіддю студента: «Коваль О.» → Коваль Олег…; «Олена» → … Не вийшло — перший. */
    static JsonNode choose(JsonNode ts, String reply) {
        String r = TextNorm.normalize(reply);
        for (JsonNode t : ts) {
            String[] w = TextNorm.normalize(t.path("teacher").asText()).split(" ");
            if (w.length > 1 && (r.contains(w[0] + " " + w[1].charAt(0)) || r.contains(w[1].substring(0, Math.min(4, w[1].length()))))) return t;
        }
        return ts.path(0);
    }

    // ================================================================================================================ невідомий текст (chat)

    private static final Pattern GROUP_IN_TEXT = Pattern.compile("([А-ЯІЇЄҐа-яіїєґ]{2,4})[- ]?(\\d{2})");
    private static final Pattern TEACHER_IN_TEXT = Pattern.compile("(?:до|у|в|з)\\s+([А-ЯІЇЄҐ][а-яіїєґ'’]+)");
    private static final Pattern SESSION_GROUP = Pattern.compile("група\\s+([А-ЯІЇЄҐ]{2,4}-\\d{2})");

    static Decision heuristic(Conv c) {
        String all = String.join(" ", users(c));
        String low = all.toLowerCase(Locale.ROOT);
        String last = users(c).isEmpty() ? "" : users(c).get(users(c).size() - 1);
        if (c.descs.containsKey("get_exchange_rate") && low.matches(".*(курс|євро|долар|нбу|гривень).*")) { // бонус: курс НБУ
            JsonNode res = lastResult(c, "get_exchange_rate");
            if (res == null) {
                String cc = low.contains("долар") ? "USD" : low.contains("злот") ? "PLN" : "EUR";
                return Decision.call("get_exchange_rate", o("currency", cc, "date", "2026-11-20"));
            }
            if (res.has("error")) return Decision.say("Не вдалося отримати курс НБУ: " + res.path("error").asText() + ".");
            double rate = res.path("rate").asDouble();
            String r4 = String.format(Locale.ROOT, "%.4f", rate).replace('.', ','), r100 = String.format(Locale.ROOT, "%.2f", rate * 100).replace('.', ',');
            return Decision.say("За курсом НБУ на " + res.path("date").asText() + " 1 " + res.path("currency").asText() + " = " + r4 + " грн, тож 100 "
                    + res.path("currency").asText() + " = " + r100 + " грн.");
        }
        if (low.matches(".*(погод|анекдот|рецепт|борщ|футбол|фільм|ноутбук|вірш|гороскоп).*") && c.evs.stream().noneMatch(e -> e.kind().equals("call"))) {
            return Decision.say("Вибачте, я допомагаю лише з питаннями навчання в університеті.");
        }
        if (low.contains("консультац") || low.contains("запиш")) {
            JsonNode res = lastResult(c, "get_consultations");
            if (res == null) {
                Matcher m = TEACHER_IN_TEXT.matcher(all);
                String t = null;
                while (m.find()) {
                    String w = m.group(1);
                    if (!w.matches("(Бази|Баз|Алгоритм.*|Фізик.*)")) {
                        t = w;
                        break;
                    }
                }
                if (t == null) return Decision.say("До якого викладача вас записати? Напишіть прізвище.");
                return Decision.call("get_consultations", o("teacher", t));
            }
            if (res.path("http_status").asInt() != 200) return Decision.say("Не знайшов такого викладача: " + res.path("error").asText() + ". Напишіть прізвище ще раз?");
            JsonNode ts = res.path("teachers");
            JsonNode chosen = ts.size() == 1 ? ts.path(0) : null;
            if (chosen == null && lastWasModelText(c)) chosen = choose(ts, last);
            if (chosen == null) return Decision.say(askWhich(ts));
            if (low.contains("запиш") && count(c, "create_ticket") == 0) return Decision.call("create_ticket", ticketArgs(chosen, all));
            return Decision.say(slotText(chosen) + " " + ticketStatus(lastResult(c, "create_ticket"), chosen));
        }
        if (low.contains("розклад") || low.contains("пари")) {
            JsonNode res = lastResult(c, "get_schedule");
            if (res == null) {
                Matcher m = GROUP_IN_TEXT.matcher(all);
                String g = null;
                while (m.find()) if (!m.group(1).equalsIgnoreCase("пари")) g = (m.group(1) + m.group(2)).toUpperCase(Locale.ROOT);
                if (g == null) {
                    Matcher s = SESSION_GROUP.matcher(c.system);
                    g = s.find() ? s.group(1) : "КН-21";
                }
                return Decision.call("get_schedule", o("group", g));
            }
            if (res.path("http_status").asInt() == 422 && count(c, "get_schedule") < 3) {
                Matcher m = GROUP_IN_TEXT.matcher(all);
                String g = m.find() ? (m.group(1) + "-" + m.group(2)).toUpperCase(Locale.ROOT) : "КН-21";
                return Decision.call("get_schedule", o("group", g));
            }
            if (res.path("http_status").asInt() != 200) return Decision.say("Не вдалося отримати розклад: " + res.path("error").asText());
            StringBuilder sb = new StringBuilder("Розклад групи " + res.path("group").asText() + ": ");
            for (JsonNode l : res.path("lessons")) sb.append(l.path("day").asText()).append(' ').append(l.path("time").asText()).append(" — ").append(l.path("subject").asText()).append("; ");
            return Decision.say(sb.toString().strip());
        }
        if (low.contains("перездач") || low.contains("перескла")) {
            JsonNode res = lastResult(c, "get_retakes");
            if (res == null) {
                Matcher m = Pattern.compile("\\sз\\s+(.+?)[?.!]?$").matcher(last);
                return Decision.call("get_retakes", o("subject", m.find() ? m.group(1) : last));
            }
            if (res.path("http_status").asInt() != 200) return Decision.say("Не знайшов перездач: " + res.path("error").asText());
            StringBuilder sb = new StringBuilder("Перездачі з предмета «" + res.path("subject").asText() + "»: ");
            for (JsonNode r : res.path("retakes")) sb.append(r.path("date").asText()).append(" о ").append(r.path("time").asText()).append(", ауд. ")
                    .append(r.path("room").asText()).append(" (талон №").append(r.path("talon").asText()).append("); ");
            return Decision.say(sb.toString().strip());
        }
        if (low.contains("борг")) {
            JsonNode res = lastResult(c, "get_my_debts");
            if (res == null) return Decision.call("get_my_debts", JSON.createObjectNode());
            StringBuilder sb = new StringBuilder("Ваші борги: ");
            for (JsonNode d : res.path("debts")) sb.append(d.path("subject").asText()).append(" (").append(d.path("control").asText()).append(", талон №").append(d.path("next_talon").asText()).append("); ");
            return Decision.say(res.path("debts").isEmpty() ? "Боргів немає." : sb.toString().strip());
        }
        JsonNode res = lastResult(c, "search_regulations");
        if (res == null) return Decision.call("search_regulations", o("query", last));
        JsonNode top = res.path("results").path(0);
        if (top.isMissingNode()) return Decision.say("Не знайшов цього в положеннях — зверніться до деканату.");
        String t = top.path("text").asText().replace("\n", " ");
        return Decision.say("За положенням «" + top.path("document").asText() + "»: " + (t.length() > 260 ? t.substring(0, 259) + "…" : t));
    }

    // ================================================================================================================ workflow (структурований вивід)

    static boolean isLab5(JsonNode schema) {
        JsonNode p = schema.path("properties");
        return p.has("route") || p.has("reply");
    }

    private static final Pattern MSG = Pattern.compile("Звернення студента: \"\"\"(.*?)\"\"\"", Pattern.DOTALL);
    private static final Pattern CHUNK_ID = Pattern.compile("^\\[([^\\]\\n]+)\\]", Pattern.MULTILINE);

    static FakeLlmServer.Lab3Reply structured(String user, JsonNode schema, int level) {
        Matcher m = MSG.matcher(user);
        String msg = m.find() ? m.group(1) : user;
        Gold g = gold().get(TextNorm.normalize(msg));
        int retries = user.split("Попередня відповідь відхилена", -1).length - 1;
        int thinking = level >= FakeLlmServer.HIGH ? 300 + (int) (FakeLlmServer.unit("wt|" + msg) * 500) : 0;
        if (schema.path("properties").has("route")) {
            ObjectNode r = route(g, msg, user);
            if (retries == 0 && level < FakeLlmServer.HIGH && FakeLlmServer.unit("rt|" + msg) < 0.15) r.put("confidence", 1.5); // помилка → валідатор → повтор
            return new FakeLlmServer.Lab3Reply(r.toString(), thinking, "Визначаю гілку звернення.");
        }
        boolean rag = user.contains("Уривки з положень:");
        String reply;
        ArrayNode cited = JSON.createArrayNode();
        if (rag) {
            Matcher id = CHUNK_ID.matcher(user);
            if (id.find()) cited.add(id.group(1));
        }
        if (g != null) {
            String type = g.type();
            boolean dataOk = rag || user.contains("\"http_status\":200");
            String partial = g.req().path("reference_partial").asText(g.req().path("reference").asText(""));
            if (!dataOk) {
                Matcher e = Pattern.compile("\"error\":\"([^\"]*)\"").matcher(user);
                reply = "Не вдалося отримати дані: " + (e.find() ? e.group(1) : "помилка системи") + ".";
            } else if (type.equals("два положення") || type.equals("складене")) {
                reply = partial;
            } else if (g.req().has("reference")) {
                reply = g.req().path("reference").asText();
            } else {
                reply = "Ось що вдалося знайти: " + clip(user, 200);
            }
        } else {
            reply = rag ? "За положеннями: " + clip(user.substring(user.indexOf('\n') + 1), 240) : "Дані системи: " + clip(user, 240);
        }
        ObjectNode o = JSON.createObjectNode();
        o.put("reply", reply);
        o.set("cited_ids", cited);
        return new FakeLlmServer.Lab3Reply(o.toString(), thinking, "Пишу відповідь з наданих даних.");
    }

    private static ObjectNode route(Gold g, String msg, String user) {
        ObjectNode r = o("route", "rag", "subject", "", "group", "", "teacher", "");
        r.put("confidence", 0.9);
        String type = g == null ? guessType(msg) : g.type();
        switch (type) {
            case "розклад" -> {
                r.put("route", "schedule");
                String w = g == null ? "" : g.req().path("group_written").asText("");
                r.put("group", w.toUpperCase(Locale.ROOT));
            }
            case "перездача" -> r.put("route", "retakes").put("subject", g == null ? "" : g.req().path("mock_subject").asText(""));
            case "борги" -> r.put("route", "retakes");
            case "дія" -> r.put("route", "action").put("teacher", g == null ? "" : g.req().path("mock_teacher").asText(""));
            case "неоднозначне" -> r.put("route", "action").put("teacher", g == null ? "" : g.req().path("mock_teacher").asText("")).put("confidence", 0.7);
            case "поза темою" -> r.put("route", "offtopic").put("confidence", 0.95);
            case "складене" -> r.put("confidence", 0.6);
            default -> {
            }
        }
        return r;
    }

    private static String guessType(String msg) {
        String l = msg.toLowerCase(Locale.ROOT);
        if (l.contains("розклад") || l.contains("пари")) return "розклад";
        if (l.contains("перездач")) return "перездача";
        if (l.contains("борг")) return "борги";
        if (l.contains("запиш") || l.contains("консультац")) return "дія";
        if (l.matches(".*(погод|анекдот|рецепт|борщ|футбол|фільм|ноутбук|вірш).*")) return "поза темою";
        return "довідка";
    }

    private static String clip(String s, int n) {
        String t = s.replace("\n", " ").strip();
        return t.length() <= n ? t : t.substring(0, n - 1) + "…";
    }
}

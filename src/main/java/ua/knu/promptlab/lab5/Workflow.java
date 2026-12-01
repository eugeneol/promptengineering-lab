package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.CallOptions;
import ua.knu.promptlab.LlmClient;
import ua.knu.promptlab.LlmResponse;
import ua.knu.promptlab.ToolCall;
import ua.knu.promptlab.lab3.AnswerCache;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Лабораторна 5, крок 1. Workflow — шлях задає КОД (слайди 11–12), модель виконує окремі дії:
 * <pre>
 * роутер (1 виклик моделі, структурований вивід як у лабі 3; валідатор + повтор як JsonGate)
 *   → {route: rag | schedule | retakes | action | human | offtopic, confidence, subject, group, teacher}
 *   впевненість &lt; 0,5 → human (поріг «авто чи людина» з лаби 3)
 * rag       — ОДИН гібридний пошук за текстом звернення + відповідь з уривків (1 виклик моделі)
 * schedule  — ОДИН get_schedule з витягнутою групою + відповідь (1 виклик)
 * retakes   — get_retakes(subject) або, якщо предмета немає, get_my_debts + відповідь (1 виклик)
 * action    — get_consultations(teacher) → ПЕРШИЙ викладач і перший час (код не перепитує) → підтвердження (batch: «N») → повідомлення
 * human / offtopic — шаблонна відповідь (0 викликів)
 * </pre>
 * Складене звернення workflow обробляє лише однією гілкою — так і задумано: це межа workflow (слайд 12).
 */
public final class Workflow {

    public static final int MAX_RETRIES = 2;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Рішення роутера (route = human, якщо ворота здалися). */
    public record Route(String route, double confidence, String subject, String group, String teacher, int attempts, List<String> errors) {
    }

    private final LlmClient client;
    private final Tools tools;
    private final AnswerCache cache;
    private final CallOptions options;
    private final Human human;
    private final String group;
    private final String tag;
    private int newCalls, cachedCalls;
    private Route lastRoute;
    private static volatile boolean anyNewCall;

    public Workflow(LlmClient client, Tools tools, AnswerCache cache, CallOptions options, Human human, String group, String tag) {
        this.client = client;
        this.tools = tools;
        this.cache = cache;
        this.options = options;
        this.human = human;
        this.group = group;
        this.tag = tag;
    }

    public int newCalls() {
        return newCalls;
    }

    public int cachedCalls() {
        return cachedCalls;
    }

    public Route lastRoute() {
        return lastRoute;
    }

    /** Одне звернення — весь шлях workflow; траса в тому самому форматі, що в агента. */
    public Trace run(String message) {
        Trace t = new Trace();
        t.student(message);
        int[] no = {0};
        Route r = route(message, t, no);
        lastRoute = r;
        String reply;
        switch (r.route()) {
            case "rag" -> {
                Tools.Result s = step(t, ++no[0], new ToolCall(null, Tools.SEARCH, obj("query", message)));
                reply = answer(message, ragUser(message, s.forModel()), t, ++no[0]);
            }
            case "schedule" -> {
                String g = r.group().isBlank() ? group : r.group().strip().toUpperCase(Locale.ROOT);
                Tools.Result s = step(t, ++no[0], new ToolCall(null, Tools.SCHEDULE, obj("group", g)));
                reply = answer(message, AgentPrompts.wfDataUser(message, "розклад групи " + g, s.forModel()), t, ++no[0]);
            }
            case "retakes" -> {
                Tools.Result s = r.subject().isBlank()
                        ? step(t, ++no[0], new ToolCall(null, Tools.DEBTS, JSON.createObjectNode()))
                        : step(t, ++no[0], new ToolCall(null, Tools.RETAKES, obj("subject", r.subject())));
                reply = answer(message, AgentPrompts.wfDataUser(message, r.subject().isBlank() ? "борги студента" : "перездачі", s.forModel()), t, ++no[0]);
            }
            case "action" -> reply = action(message, r, t, no);
            case "offtopic" -> reply = AgentPrompts.WF_OFFTOPIC;
            default -> {
                t.finish(Trace.End.HANDOFF, AgentPrompts.WF_HUMAN);
                return t;
            }
        }
        t.finish(Trace.End.TEXT, reply);
        return t;
    }

    // ------------------------------------------------------------------------------------------------------------------ роутер

    private Route route(String message, Trace t, int[] no) {
        String user = AgentPrompts.routerUser(message, group);
        List<String> errors = new ArrayList<>();
        for (int a = 1; a <= 1 + MAX_RETRIES; a++) {
            AnswerCache.Entry e = call(AgentPrompts.ROUTER_SYSTEM, user, AgentPrompts.routerSchema());
            JsonNode n = parse(e.text());
            String err = validateRoute(n);
            String shown = n == null ? e.text() : "route=" + n.path("route").asText() + ", confidence=" + n.path("confidence").asText()
                    + nz(", subject=", n.path("subject").asText("")) + nz(", group=", n.path("group").asText("")) + nz(", teacher=", n.path("teacher").asText(""));
            t.turn(++no[0], "роутер → " + shown + (err == null ? "" : " (відхилено: " + err + ")"), List.of(), e.inputTokens(), e.outputTokens(),
                    e.thinkingTokens(), e.latencyMs(), false);
            if (err == null) {
                double conf = n.path("confidence").asDouble();
                String route = conf < AgentPrompts.CONFIDENCE_THRESHOLD ? "human" : n.path("route").asText();
                return new Route(route, conf, n.path("subject").asText("").strip(), n.path("group").asText("").strip(), n.path("teacher").asText("").strip(), a, errors);
            }
            errors.add(err);
            user = user + "\n\nПопередня відповідь відхилена: " + err + ". Виправ і поверни JSON знову.";
        }
        return new Route("human", 0, "", "", "", 1 + MAX_RETRIES, errors);
    }

    /** Валідатор роутера: null — гаразд, інакше речення-причина (піде моделі при повторі). */
    public static String validateRoute(JsonNode n) {
        if (n == null || !n.isObject()) return "відповідь не є JSON-об'єктом за схемою";
        String route = n.path("route").asText("");
        if (!AgentPrompts.ROUTES.contains(route)) return "route має бути одним із " + AgentPrompts.ROUTES;
        if (!n.path("confidence").isNumber()) return "confidence має бути числом від 0 до 1";
        double c = n.path("confidence").asDouble();
        if (c < 0 || c > 1) return "confidence має бути від 0 до 1";
        if (route.equals("action") && n.path("teacher").asText("").isBlank() && n.path("subject").asText("").isBlank())
            return "для action потрібні teacher або subject";
        return null;
    }

    private static String nz(String label, String v) {
        return v == null || v.isBlank() ? "" : label + v;
    }

    // ------------------------------------------------------------------------------------------------------------------ гілки

    private String action(String message, Route r, Trace t, int[] no) {
        ObjectNode args = JSON.createObjectNode();
        args.put("kind", "consultation");
        args.put("subject", r.subject().isBlank() ? "консультація" : r.subject());
        if (!r.teacher().isBlank()) {
            Tools.Result s = step(t, ++no[0], new ToolCall(null, Tools.CONSULTATIONS, obj("teacher", r.teacher())));
            JsonNode first = s.forModel().path("teachers").path(0); // код бере ПЕРШОГО — не перепитує (межа workflow)
            if (first.isObject()) {
                args.put("teacher", first.path("teacher").asText());
                if (r.subject().isBlank()) args.put("subject", first.path("subject").asText());
                JsonNode slot = first.path("slots").path(0);
                if (slot.isObject()) args.put("date", slot.path("date").asText()).put("time", slot.path("time").asText()).put("room", slot.path("room").asText());
            } else {
                args.put("teacher", r.teacher());
            }
        }
        args.put("text", message);
        int step = ++no[0];
        ToolCall c = new ToolCall(null, Tools.CREATE_TICKET, args);
        String what = Tools.ticketText(args);
        boolean yes = human.approve(step, c, what);
        String confirmation = human.lastAnswer() != null ? human.lastAnswer() : yes ? "y" : "N";
        Tools.Result res = yes ? tools.createTicket(args, Tools.APPROVER) : Tools.refused(null);
        t.codeStep(step, List.of(new Trace.Call(step, c.name(), args, res.summary(), res.status(), res.ticketRefused(), res.ticketCreated(), 0, confirmation)));
        if (res.ticketCreated()) return "Готово: звернення " + res.forModel().path("id").asText() + " створено (" + what + ").";
        if (res.ticketRefused()) return "Звернення не створено: ви не підтвердили (" + what + ").";
        return "Звернення не створено: " + res.summary() + ".";
    }

    private Tools.Result step(Trace t, int no, ToolCall c) {
        Tools.Result r = tools.execute(c);
        t.codeStep(no, List.of(new Trace.Call(no, c.name(), c.args(), r.summary(), r.status(), false, false, r.retries503())));
        return r;
    }

    /** Повідомлення для відповіді з уривків: «[id] Документ: …; розділ: …» + текст, як RagPrompts.userRag лаби 4. */
    static String ragUser(String message, JsonNode search) {
        StringBuilder sb = new StringBuilder("Уривки з положень:\n\n");
        for (JsonNode h : search.path("results")) {
            sb.append('[').append(h.path("id").asText()).append("] Документ: ").append(h.path("document").asText());
            if (h.hasNonNull("section")) sb.append("; розділ: ").append(h.path("section").asText());
            sb.append('\n').append(h.path("text").asText()).append("\n\n");
        }
        return sb.append("Звернення студента: \"\"\"").append(message).append("\"\"\"").toString();
    }

    private String answer(String message, String user, Trace t, int no) {
        String u = user;
        String last = null;
        for (int a = 1; a <= 1 + MAX_RETRIES; a++) {
            AnswerCache.Entry e = call(AgentPrompts.WF_ANSWER_SYSTEM, u, AgentPrompts.replySchema());
            JsonNode n = parse(e.text());
            String reply = n == null ? "" : n.path("reply").asText("").strip();
            t.turn(no, reply.isBlank() ? "(порожня відповідь)" : "відповідь: " + reply, List.of(), e.inputTokens(), e.outputTokens(),
                    e.thinkingTokens(), e.latencyMs(), false);
            if (!reply.isBlank()) return reply;
            last = e.text();
            u = user + "\n\nПопередня відповідь відхилена: поле reply порожнє або не JSON. Поверни JSON з непорожнім reply.";
            no++;
        }
        return last == null ? "" : last;
    }

    // ------------------------------------------------------------------------------------------------------------------ виклик моделі

    private AnswerCache.Entry call(String system, String user, JsonNode schema) {
        int maxTokens = options.effort() == CallOptions.Effort.HIGH ? Agent.MAX_TOKENS_HIGH : Agent.MAX_TOKENS;
        JsonNode body = client.buildJsonRequest(system, user, schema, maxTokens, options);
        String key = AnswerCache.key(client, body, tag);
        var hit = cache.get(key);
        if (hit.isPresent()) {
            cachedCalls++;
            return hit.get();
        }
        long ms = client.requestDelayMs();
        if (anyNewCall && ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        anyNewCall = true;
        LlmResponse r = client.askJson(system, user, schema, maxTokens, options);
        newCalls++;
        AnswerCache.Entry e = new AnswerCache.Entry(r.text(), r.inputTokens(), r.outputTokens(), r.thinkingTokens(), r.latencyMs(), r.stopReason(), r.rawStopReason());
        cache.put(key, e);
        return e;
    }

    private static JsonNode parse(String text) {
        try {
            JsonNode n = JSON.readTree(text == null ? "" : text.strip());
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static ObjectNode obj(String k, String v) {
        ObjectNode o = JSON.createObjectNode();
        o.put(k, v);
        return o;
    }
}

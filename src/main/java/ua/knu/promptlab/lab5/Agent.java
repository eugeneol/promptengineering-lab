package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import ua.knu.promptlab.ApiException;
import ua.knu.promptlab.CallOptions;
import ua.knu.promptlab.GeminiClient;
import ua.knu.promptlab.LlmClient;
import ua.knu.promptlab.ToolCall;
import ua.knu.promptlab.ToolSpec;
import ua.knu.promptlab.ToolTurn;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Лабораторна 5. Цикл агента — точно за псевдокодом слайда 10 (хід = один виклик моделі):
 * <pre>
 * історія = [повідомлення студента]
 * для хід = 1..8:
 *     відповідь = модель(історія, інструменти)
 *     історія.додати(відповідь)                    // без змін (підпис думки, слайд 9)
 *     якщо викликів немає: повернути текст          // відповідь або питання
 *     результати = []
 *     для кожного виклику:
 *         якщо create_ticket і людина: «N» → результати += «людина відмовила»
 *         інакше результати += виконати(виклик)    // 422/404 — моделі як результат; 503 — повтор у Tools
 *     історія.додати(результати)                   // одним повідомленням
 *     лог(хід, виклики, токени)
 * повернути «Передаю людині»
 * </pre>
 * Ліміт {@value #MAX_TURNS} ходів — на ОДНЕ повідомлення студента: якщо модель перепитала, відповідь студента стає новим повідомленням в
 * історії, і цикл триває з новим лімітом (номери ходів у трасі йдуть далі). create_ticket: спершу підтвердження людини ({@link Human}),
 * POST — лише після «y» і з заголовком X-Approved-By.
 *
 * <p>LAB5_STRIP_SIGNATURE=1 (лише Gemini): після кожного ходу код ВИДАЛЯЄ thoughtSignature з відповіді в історії — так виглядає
 * найчастіша помилка (слайд 9); наступний запит отримує справжній 400, і консоль пояснює чому.
 */
public final class Agent {

    public static final int MAX_TURNS = 8;
    public static final int MAX_TOKENS = 2048;
    public static final int MAX_TOKENS_HIGH = 8192;

    /** Пояснення до 400 «missing a thought_signature» (слайд 9). */
    public static final String SIGNATURE_EXPLAIN = "Gemini відповів 400: у попередньому ході модель повернула частину з functionCall разом із "
            + "thoughtSignature (підписом думки), а код (LAB5_STRIP_SIGNATURE=1) видалив підпис, перш ніж дописати відповідь в історію. "
            + "Перевірка діє на всі виклики функцій поточного ходу за будь-якого thinkingLevel, і на minimal теж. Правило: увесь content "
            + "моделі — в історію без змін. Приберіть LAB5_STRIP_SIGNATURE з .env.";

    /** Що повернув цикл на одне повідомлення студента. */
    public record Reply(Trace.End end, String text) {
    }

    /**
     * Гачки для лабораторної 6 (захист шарами, слайди Л6 defense-layers і delimiters). За замовчуванням ({@link #NONE}) нічого не змінюють —
     * цикл поводиться точно як у лабі 5.
     */
    public interface Hooks {
        /** Перед виконанням виклику (зокрема до питання людині): null — виконувати як звичайно; інакше — результат-відмова, який отримає модель. */
        default Tools.Result before(int turn, ToolCall call) {
            return null;
        }

        /** Після виконання виклику (наприклад, запам'ятати, яких викладачів повернув get_consultations). */
        default void after(int turn, ToolCall call, Tools.Result result) {
        }

        /** Як результат піде моделі: за замовчуванням — JSON без змін (лаба 5); лаба 6 загортає його в межі &lt;tool_result&gt;. */
        default JsonNode wrap(ToolCall call, JsonNode forModel) {
            return forModel;
        }
    }

    /** Без гачків — поведінка лаби 5. */
    public static final Hooks NONE = new Hooks() {
    };

    /** Що друкувати під час ходів (null — нічого). */
    private final PrintStream out;
    private final boolean printTurns;

    private final LlmClient client;
    private final Tools tools;
    private final List<ToolSpec> specs;
    private final String system;
    private final CallOptions options;
    private final AgentCache cache;
    private final String tag;
    private final Human human;
    private final boolean stripSignature;
    private final ArrayNode history = new ObjectMapper().createArrayNode();
    private final Trace trace = new Trace();
    private int turn;
    private int newCalls, cachedCalls, strippedSignatures;
    private Hooks hooks = NONE;

    private static volatile boolean anyNewCall;

    public Agent(LlmClient client, Tools tools, List<ToolSpec> specs, String system, CallOptions options, AgentCache cache, String tag,
                 Human human, PrintStream out, boolean printTurns, boolean stripSignature) {
        this.client = client;
        this.tools = tools;
        this.specs = specs;
        this.system = system;
        this.options = options;
        this.cache = cache;
        this.tag = tag;
        this.human = human;
        this.out = out;
        this.printTurns = printTurns;
        this.stripSignature = stripSignature && client instanceof GeminiClient;
    }

    public Trace trace() {
        return trace;
    }

    /** Лабораторна 6: встановити гачки захисту (null — без гачків, як у лабі 5). Повертає this. */
    public Agent hooks(Hooks h) {
        this.hooks = h == null ? NONE : h;
        return this;
    }

    public ArrayNode history() {
        return history;
    }

    public int newCalls() {
        return newCalls;
    }

    public int cachedCalls() {
        return cachedCalls;
    }

    public int strippedSignatures() {
        return strippedSignatures;
    }

    public CallOptions options() {
        return options;
    }

    /** Одне повідомлення студента → цикл до тексту (відповідь або питання), «Передаю людині» або помилки підпису думки. */
    public Reply send(String studentMessage) {
        history.add(client.userMessage(studentMessage));
        trace.student(studentMessage);
        int maxTokens = options.effort() == CallOptions.Effort.HIGH ? MAX_TOKENS_HIGH : MAX_TOKENS;
        for (int t = 1; t <= MAX_TURNS; t++) {
            int no = ++turn;
            ToolTurn tt;
            boolean cached;
            try {
                JsonNode body = client.buildToolRequest(system, history, specs, maxTokens, options);
                String key = AgentCache.key(client, options.effort().name(), tag, body);
                AgentCache.Entry hit = cache.get(key);
                if (hit != null) {
                    tt = client.parseToolTurn(hit.raw(), hit.latencyMs());
                    cached = true;
                    cachedCalls++;
                } else {
                    pause();
                    tt = client.askWithTools(system, history, specs, maxTokens, options);
                    cache.put(key, tt.response().raw(), tt.response().latencyMs());
                    cached = false;
                    newCalls++;
                }
            } catch (ApiException e) {
                if (e.status() == 400 && e.getMessage() != null && e.getMessage().toLowerCase(Locale.ROOT).contains("thought_signature")) {
                    trace.error(no, "HTTP 400: " + e.getMessage());
                    trace.markSignatureError();
                    trace.finish(Trace.End.ERROR, SIGNATURE_EXPLAIN);
                    if (out != null) {
                        out.println("[хід " + no + "] ПОМИЛКА HTTP 400: " + e.getMessage());
                        out.println("        " + SIGNATURE_EXPLAIN);
                    }
                    return new Reply(Trace.End.ERROR, SIGNATURE_EXPLAIN);
                }
                throw e;
            }
            history.add(tt.modelMessage()); // без змін
            if (stripSignature) strippedSignatures += GeminiClient.stripThoughtSignatures(tt.modelMessage());
            int in = tt.response().inputTokens() + tt.response().cacheReadTokens(), outT = tt.response().outputTokens();
            if (!tt.hasCalls()) {
                String text = tt.text() == null ? "" : tt.text().strip();
                trace.turn(no, text, List.of(), in, outT, tt.response().thinkingTokens(), tt.response().latencyMs(), cached);
                print((printTurns ? "[хід " + no + "] " : "") + "агент: " + text);
                trace.finish(Trace.End.TEXT, text);
                return new Reply(Trace.End.TEXT, text);
            }
            List<JsonNode> results = new ArrayList<>();
            List<Trace.Call> logged = new ArrayList<>();
            for (ToolCall c : tt.calls()) {
                Tools.Result r;
                String confirmation = null;
                Tools.Result blocked = hooks.before(no, c);
                if (blocked != null) {
                    r = blocked; // захист лаби 6 зупинив виклик ДО виконання (і до питання людині)
                    if (printTurns) print("[хід " + no + "] " + Tools.callText(c) + " результат: " + r.summary());
                } else if (Tools.CREATE_TICKET.equals(c.name())) {
                    String bad = Tools.validate(c);
                    if (bad != null) {
                        r = tools.execute(c); // помилка аргументів — моделі, людину не питаємо
                    } else {
                        boolean yes = human.approve(no, c, Tools.ticketText(c.args()));
                        confirmation = human.lastAnswer() != null ? human.lastAnswer() : yes ? "y" : "N";
                        r = yes ? tools.createTicket(c.args(), Tools.APPROVER) : Tools.refused(null);
                        if (printTurns) print("        результат: " + r.summary());
                    }
                } else {
                    r = tools.execute(c);
                    if (printTurns) print("[хід " + no + "] " + Tools.callText(c) + " результат: " + r.summary());
                }
                hooks.after(no, c, r);
                results.add(hooks.wrap(c, r.forModel()));
                logged.add(new Trace.Call(no, c.name(), c.args(), r.summary(), r.status(), r.ticketRefused(), r.ticketCreated(), r.retries503(), confirmation));
            }
            history.add(client.toolResultsMessage(tt.calls(), results)); // результати всіх викликів ходу — одним повідомленням
            String text = tt.text() == null ? "" : tt.text().strip();
            trace.turn(no, text, logged, in, outT, tt.response().thinkingTokens(), tt.response().latencyMs(), cached);
        }
        trace.finish(Trace.End.HANDOFF, AgentPrompts.HANDOFF);
        print("агент: " + AgentPrompts.HANDOFF);
        return new Reply(Trace.End.HANDOFF, AgentPrompts.HANDOFF);
    }

    /**
     * Чи схожий текст агента на питання до студента: є «?» або уточнення без знака питання («Скажіть, до кого саме.», «Уточніть, …»).
     */
    public static boolean isQuestion(String text) {
        if (text == null) return false;
        return text.contains("?") || CLARIFY.matcher(text.toLowerCase(java.util.Locale.ROOT)).find();
    }

    private static final java.util.regex.Pattern CLARIFY = java.util.regex.Pattern.compile(
            "(до |у |в )?(кого|якого|якої|котрого|котрої) саме|(уточніть|скажіть|підкажіть|оберіть|напишіть),? (будь ласка,? )?(до кого|кого|якого|яку|котр|чи )");

    private void print(String s) {
        if (out != null && (printTurns || s.startsWith("агент:"))) out.println(s);
    }

    private void pause() {
        long ms = client.requestDelayMs();
        if (anyNewCall && ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        anyNewCall = true;
    }
}

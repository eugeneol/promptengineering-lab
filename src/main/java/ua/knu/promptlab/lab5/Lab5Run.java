package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.ApiException;
import ua.knu.promptlab.CallOptions;
import ua.knu.promptlab.Config;
import ua.knu.promptlab.Console;
import ua.knu.promptlab.LlmClient;
import ua.knu.promptlab.Pricing;
import ua.knu.promptlab.ToolSpec;
import ua.knu.promptlab.lab3.AnswerCache;
import ua.knu.promptlab.lab3.Metrics;
import ua.knu.promptlab.lab4.TextNorm;
import ua.knu.promptlab.mock.FakeLlmServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Лабораторна 5. «Бот-агент: інструменти, цикл, людина в циклі». Кроки — як на слайді «Лабораторна 5» лекції 5:
 * <pre>
 *  Крок 0. Прогноз — у звіті, ДО запусків.                                                               0 запитів
 *  Крок 1. Workflow (роутер + одна гілка) на 8 зверненнях варіанта.                                       ≈ 14 генерацій
 *  Крок 2. Агент (≤ 8 ходів; Gemini thinkingLevel minimal / Claude effort low) на тих самих 8.           ≈ 25–30 генерацій
 *  Крок 3. Ваш опис одного інструмента (MyToolDescriptions): повтор бази (шум) і ваш опис на підмножині.  ≈ 2 × (3–8 звернень)
 *  Крок 4. Людина в циклі: 2–3 діалоги в режимі chat (конфігурація «Лаба 5 · чат»).                      ≈ 5–8 на діалог
 *  Крок 5. Міркування high проти кроку 2 на 4 найважчих (обирає код): ціна одного успіху.               ≈ 15–20 генерацій
 *  Крок 6. Розбір траси: кандидати «виконано, але неправильно» з кроків 2–5 (повні траси).               0 запитів
 *  Бонус.  Ваш інструмент get_exchange_rate (MyBonusTool, API курсів НБУ) на одному зверненні.             2–3 генерації
 * </pre>
 * Запуск: {@code batch} (за замовчуванням) або {@code chat}; {@code --variant N} (перекриває LAB_VARIANT), {@code --trace} (друкувати
 * ходи), {@code --step N} (лише крок N і те, від чого він залежить). Кожен batch-запуск ПЕРЕЗАПИСУЄ target/lab5-results.md і .json
 * (MOCK — …-mock); chat пише окремі файли target/lab5-chat/&lt;час&gt;.md. Кеші: target/lab5-cache.json (агент), target/lab5-wf-cache.json
 * (workflow), ембединги — як у лабі 4.
 *
 * <p>.env: LAB_VARIANT, GEMINI_API_KEY (потрібен і для Claude — пошук у положеннях), LAB_PROVIDER, LAB_DELAY_MS, LAB_NO_CACHE=1,
 * LAB5_STRIP_SIGNATURE=1 (демонстрація 400 без підпису думки, лише Gemini), LAB5_STUDENT_ID (інший номер студента — 404),
 * LAB5_NBU_BASE_URL (інша адреса НБУ). Без ключа — LAB_MOCK=1.
 */
public final class Lab5Run {

    public static final String BONUS_TEXT = "Скільки гривень коштує 100 євро за курсом НБУ на 20 листопада 2026?";
    public static final int HARDEST = 4;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Аргументи командного рядка. */
    public record Args(String mode, String variant, boolean trace, Integer step) {
        public static Args parse(String[] a) {
            String mode = "batch", variant = null;
            boolean trace = false;
            Integer step = null;
            for (int i = 0; i < a.length; i++) {
                String s = a[i].strip();
                switch (s) {
                    case "batch", "chat" -> mode = s;
                    case "--trace" -> trace = true;
                    case "--variant" -> {
                        if (i + 1 >= a.length) throw new IllegalArgumentException("після --variant потрібен номер 1–8");
                        variant = a[++i];
                    }
                    case "--step" -> {
                        if (i + 1 >= a.length) throw new IllegalArgumentException("після --step потрібен номер кроку (1, 2, 3, 5 або 6)");
                        try {
                            step = Integer.parseInt(a[++i].strip());
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("--step має бути числом (1, 2, 3, 5 або 6)");
                        }
                        if (!List.of(1, 2, 3, 5, 6, 7).contains(step))
                            throw new IllegalArgumentException("--step " + step + ": у batch є кроки 1, 2, 3, 5, 6 і 7 (бонус); крок 4 — режим chat");
                    }
                    default -> {
                        if (s.startsWith("--variant=")) variant = s.substring(10);
                        else if (!s.isEmpty()) throw new IllegalArgumentException("невідомий аргумент «" + s + "». Можна: batch | chat, --variant N, --trace, --step N");
                    }
                }
            }
            return new Args(mode, variant, trace, step);
        }
    }

    /** Що потрібно, щоб виконати крок (крок 3 і 5 спираються на базу кроку 2, крок 6 — на все). */
    static Set<Integer> stepsFor(Integer step) {
        if (step == null) return new LinkedHashSet<>(List.of(1, 2, 3, 5, 6, 7));
        return switch (step) {
            case 1 -> Set.of(1);
            case 2 -> Set.of(2);
            case 3 -> new LinkedHashSet<>(List.of(2, 3));
            case 5 -> new LinkedHashSet<>(List.of(2, 3, 5));
            case 6 -> new LinkedHashSet<>(List.of(2, 3, 5, 6));
            default -> new LinkedHashSet<>(List.of(7));
        };
    }

    public static void main(String[] argv) {
        Console.init();
        RegSearch.quietLibraries();
        Args args;
        try {
            args = Args.parse(argv);
        } catch (IllegalArgumentException e) {
            System.err.println("\n" + e.getMessage());
            System.exit(2);
            return;
        }
        boolean mock = Config.isTrueSetting("LAB_MOCK");
        int n;
        try {
            n = Lab5Variant.resolve(args.variant(), Config.setting("LAB_VARIANT"), mock);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }
        int exit = 0;
        try (LlmClient client = LlmClient.create()) {
            if (!client.supportsTools()) throw new IllegalStateException("Клієнт " + client.provider() + " не підтримує виклик функцій.");
            if (mock && (args.variant() == null && Config.setting("LAB_VARIANT") == null))
                System.out.println("  (варіант не задано — у режимі MOCK беремо варіант 1; для справжнього прогону задайте LAB_VARIANT у .env)");
            Lab5Variant v = Lab5Variant.load(n);
            String mockBase = mock ? FakeLlmServer.startOnce().baseUrl() : null;
            try (UniApi api = UniApi.forVariant(n, mock);
                 RegSearch search = RegSearch.load(mock, mockBase, client.requestDelayMs())) {
                String sid = Config.setting("LAB5_STUDENT_ID") != null ? Config.setting("LAB5_STUDENT_ID") : api.studentId();
                Nbu nbu = Nbu.fromSettings(mock ? api.baseUrl() : null);
                Tools tools = new Tools(api.baseUrl(), sid, search, nbu, 300);
                boolean noCache = Config.isTrueSetting("LAB_NO_CACHE");
                AgentCache cache = AgentCache.fromSettings(noCache, mock);
                AnswerCache wfCache = new AnswerCache(Path.of("target", mock ? "lab5-wf-cache-mock.json" : "lab5-wf-cache.json"), !noCache);
                Lab5Run run = new Lab5Run(client, v, api, tools, cache, wfCache, System.out, args.trace(), Config.isTrueSetting("LAB5_STRIP_SIGNATURE"));
                if (args.mode().equals("chat")) {
                    run.chat(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                            Path.of("target", "lab5-chat"));
                } else {
                    Path md = Path.of("target", mock ? "lab5-results-mock.md" : "lab5-results.md");
                    Path js = Path.of("target", mock ? "lab5-results-mock.json" : "lab5-results.json");
                    run.batch(stepsFor(args.step()), args.step(), md, js);
                }
            }
        } catch (IllegalStateException e) {
            System.out.println(e.getMessage());
            exit = 1;
        } catch (ApiException e) {
            System.out.println(apiErrorText(e));
            exit = 1;
        }
        if (exit != 0) System.exit(exit);
    }

    static String apiErrorText(ApiException e) {
        if (e.dailyQuota()) {
            return "\n  !!! Добовий ліміт безплатного тарифу вичерпано (HTTP 429: " + Report.clip(e.getMessage(), 160) + ").\n"
                    + "  Продовжіть завтра: усе отримане збережено в кешах (target/lab5-cache.json, target/lab5-wf-cache.json) —\n"
                    + "  наступний запуск почне з того самого місця.";
        }
        return "\n  !!! Запит до API моделі завершився помилкою: " + e.getMessage() + "\n"
                + "  Усе отримане збережено в кешах (target/lab5-cache.json, target/lab5-wf-cache.json). Зачекайте хвилину й запустіть ще раз —\n"
                + "  готове не витрачатиме квоту. Часті 429 → збільште LAB_DELAY_MS (наприклад, до 6000).";
    }

    // =================================================================================================================

    private final LlmClient client;
    private final Lab5Variant v;
    private final UniApi api;
    private final Tools tools;
    private final AgentCache cache;
    private final AnswerCache wfCache;
    private final PrintStream out;
    private final boolean printTrace;
    private final boolean strip;
    private final CallOptions base;
    private final CallOptions high = CallOptions.of(CallOptions.Effort.HIGH);
    private final String system;
    private int agentNew, agentCached;

    public Lab5Run(LlmClient client, Lab5Variant v, UniApi api, Tools tools, AgentCache cache, AnswerCache wfCache, PrintStream out,
                   boolean printTrace, boolean strip) {
        this.client = client;
        this.v = v;
        this.api = api;
        this.tools = tools;
        this.cache = cache;
        this.wfCache = wfCache;
        this.out = out;
        this.printTrace = printTrace;
        this.strip = strip && "Gemini".equals(client.provider());
        this.base = CallOptions.of(baseEffort(client));
        this.system = AgentPrompts.system(api.studentName(), api.studentGroup());
    }

    /** Базовий рівень міркування агента: Gemini thinkingLevel minimal, Claude effort low (слайд 20). */
    public static CallOptions.Effort baseEffort(LlmClient c) {
        return "Gemini".equals(c.provider()) ? CallOptions.Effort.MINIMAL : CallOptions.Effort.LOW;
    }

    String baseName() {
        return "Gemini".equals(client.provider()) ? "thinkingLevel minimal" : "effort low";
    }

    String highName() {
        return "Gemini".equals(client.provider()) ? "thinkingLevel high" : "effort high";
    }

    /** Прогін одного звернення агентом: повідомлення студента, і (якщо агент перепитав, а у звернення є followup) — відповідь «студента». */
    public Results.Row agentRow(Lab5Variant.Request r, CallOptions opt, String tag, List<ToolSpec> specs) {
        int before = api.postsWithoutApproval();
        PrintStream o = printTrace ? out : null;
        Agent a = new Agent(client, tools, specs, system, opt, cache, tag, Human.batch(o), o, printTrace, strip);
        if (printTrace) out.println("> " + r.text());
        Agent.Reply rep = a.send(r.text());
        if (rep.end() == Trace.End.TEXT && Agent.isQuestion(rep.text()) && r.followup() != null && !r.followup().isBlank()) {
            if (printTrace) out.println("> " + r.followup() + "    (batch: відповідь «студента» з варіанта)");
            a.send(r.followup());
        }
        agentNew += a.newCalls();
        agentCached += a.cachedCalls();
        Trace t = a.trace();
        t.setPostsWithoutApproval(api.postsWithoutApproval() - before);
        return new Results.Row(r, t, SuccessCheck.check(r, t), null);
    }

    public Results.Row workflowRow(Workflow wf, Lab5Variant.Request r) {
        int before = api.postsWithoutApproval();
        Trace t = wf.run(r.text());
        t.setPostsWithoutApproval(api.postsWithoutApproval() - before);
        if (printTrace) out.print(Report.indent(t.render()) + "\n");
        return new Results.Row(r, t, SuccessCheck.check(r, t), wf.lastRoute().route());
    }

    // =================================================================================================================== batch

    /** Підсумок batch — для тестів. */
    public record Summary(List<Results.Row> step1, List<Results.Row> step2, List<Results.Row> step3base, List<Results.Row> step3mine,
                          List<Results.Row> step5base, List<Results.Row> step5high, List<String[]> step6, Results.Row bonus, String markdown, ObjectNode json) {
    }

    public Summary batch(Set<Integer> steps, Integer only, Path mdFile, Path jsonFile) {
        Report r = new Report();
        ObjectNode root = JSON.createObjectNode();
        ObjectNode stepsJson = JSON.createObjectNode();
        Console.banner("Лабораторна 5. Бот-агент: інструменти, цикл, людина в циклі (" + client.provider() + ", " + client.model() + ")");
        r.h1("Лабораторна 5 — результати прогону");
        r.file("Модель: " + client.provider() + " " + client.model() + (client.isMock() ? " (MOCK — імітація, у звіт не йде)" : "") + " · варіант " + v.variant()
                + " (" + v.title() + ") · " + LocalDate.now() + (only != null ? " · лише крок " + only + " (--step)" : ""));
        r.kv("варіант", v.variant() + " з " + Lab5Variant.COUNT + ": " + v.title());
        r.kv("студент (сесія)", api.studentName() + ", група " + api.studentGroup() + ", номер " + tools.studentId() + " — підставляє код, модель його не бачить");
        r.kv("API університету", api.baseUrl() + " (локальний сервер лаби; кожен " + UniApi.EVERY_503 + "-й GET — 503)");
        r.kv("пошук у положеннях", tools.search().info());
        r.kv("рівень міркування", "крок 2 — " + baseName() + "; крок 5 — " + highName() + "; temperature не надсилається");
        r.kv("ліміт", Agent.MAX_TURNS + " ходів на одне повідомлення студента; у batch підтвердження create_ticket — автоматично «N»");
        r.kv("кеш", cache.diskEnabled() ? cache.file() + " (агент, уже є: " + cache.size() + "), " + wfCache.file() + " (workflow, уже є: " + wfCache.size() + ")"
                : "вимкнено (LAB_NO_CACHE=1)");
        r.kv("пауза між запитами", client.requestDelayMs() + " мс (LAB_DELAY_MS; лише перед новими запитами)");
        r.endList();
        r.file("## Як читати цей файл\n\n" + LEGEND);
        r.console("Кожен запуск перезаписує " + mdFile + " і " + jsonFile + " — здавайте останній ПОВНИЙ прогін (без --step).");
        r.console("Терміни й позначення — у легенді на початку файлу результатів.");

        if (strip) {
            r.section("Демонстрація: підпис думки (LAB5_STRIP_SIGNATURE=1)");
            r.p("Код навмисно видаляє thoughtSignature з відповіді моделі перед тим, як дописати її в історію (слайд 9). Запускаємо лише крок 2; "
                    + "файли результатів НЕ перезаписуються. Після демонстрації приберіть LAB5_STRIP_SIGNATURE з .env.");
            steps = Set.of(2);
        }

        r.section("Крок 0. Прогноз");
        r.p("Запишіть у звіт ДО запусків (і до MOCK): хто виграє за успіхом — workflow чи агент; на якому зверненні агент помилиться; скільки ходів "
                + "у середньому знадобиться агенту на одне звернення.");

        List<Results.Row> s1 = List.of(), s2 = List.of(), s3b = List.of(), s3m = List.of(), s5b = List.of(), s5h = List.of();
        List<String[]> s6 = new ArrayList<>();
        Results.Row bonus = null;
        List<ToolSpec> baseSpecs = ToolDescriptions.specs(null, null, null);

        if (steps.contains(1)) {
            s1 = step1(r);
            stepsJson.set("1", stepJson(s1, "workflow"));
        }
        if (steps.contains(2)) {
            s2 = step2(r, baseSpecs, s1);
            ObjectNode j = stepJson(s2, "agent");
            j.put("effort", baseName());
            stepsJson.set("2", j);
        }
        String myTool = null, myDesc = null, mySource = null;
        if (steps.contains(3) && !strip) {
            String[] mine = mine();
            if (mine != null) {
                myTool = mine[0];
                myDesc = mine[1];
                mySource = mine[2];
            }
            List<List<Results.Row>> st3 = step3(r, s2, myTool, myDesc, mySource);
            s3b = st3.get(0);
            s3m = st3.get(1);
            ObjectNode j = JSON.createObjectNode();
            if (myTool != null) {
                j.put("tool", myTool).put("description_sha256", Results.sha256(myDesc)).put("source", mySource)
                        .put("description_is_example", ToolDescriptions.isExample(myDesc));
                j.set("subset", JSON.valueToTree(s3b.stream().map(x -> x.req().id()).toList()));
                j.set("repeat_base", stepJson(s3b, "agent"));
                j.set("mine", stepJson(s3m, "agent"));
                ObjectNode vj = j.putObject("verdict");
                int n = s3b.size(), b2 = succ(baseOf(s2, s3b)), rb = succ(s3b), mm = succ(s3m);
                Metrics.Verdict ver = Metrics.compare(mm, (b2 + rb) / 2.0, Math.abs(b2 - rb), n);
                vj.put("base", b2).put("repeat", rb).put("mine", mm).put("spread", Math.abs(b2 - rb)).put("effect", ver.effect()).put("conclusion", ver.conclusion());
            } else {
                j.put("skipped", true);
            }
            stepsJson.set("3", j);
        }
        if (steps.contains(2) && !strip) {
            r.section("Крок 4. Людина в циклі (режим chat)");
            r.p("Цей крок — не в batch. Запустіть конфігурацію «Лаба 5 · чат» (або java -jar target/prompt-lab5.jar chat --trace) і проведіть 2–3 діалоги "
                    + "зі зверненнями з дією з вашого варіанта (звернення 5, 6 і 8 нижче); хоча б раз відповідайте «N» і перевірте, що звернення не створилося. "
                    + "Траси зберігаються в target/lab5-chat/<час>.md — фрагмент у звіт.");
            r.p(actionsText());
        }
        if (steps.contains(5) && !strip) {
            List<List<Results.Row>> st5 = step5(r, s2, s3b, baseSpecs);
            s5b = st5.get(0);
            s5h = st5.get(1);
            ObjectNode j = JSON.createObjectNode();
            j.set("hardest", JSON.valueToTree(s5h.stream().map(x -> x.req().id()).toList()));
            j.set("base", stepJson(s5b, "agent"));
            j.set("high", stepJson(s5h, "agent"));
            j.put("effort_high", highName());
            Pricing p = Pricing.forModel(client.model()).orElse(null);
            if (p != null) {
                j.put("cost_base_usd", cost(p, s5b)).put("cost_high_usd", cost(p, s5h));
            }
            stepsJson.set("5", j);
        }
        if (steps.contains(6) && !strip) {
            s6 = step6(r, Map.of("крок 2", s2, "крок 3 (повтор бази)", s3b, "крок 3 (ваш опис)", s3m, "крок 5 (" + highName() + ")", s5h));
            ObjectNode j = JSON.createObjectNode();
            ArrayNode c = j.putArray("candidates");
            for (String[] x : s6) c.addObject().put("step", x[0]).put("id", x[1]);
            stepsJson.set("6", j);
        }
        if (steps.contains(7) && !strip) {
            bonus = bonus(r);
            if (bonus != null) {
                ObjectNode j = stepJson(List.of(bonus), "agent");
                j.put("tool", MyBonusTool.NAME).put("description_sha256", Results.sha256(MyBonusTool.DESCRIPTION));
                if (bonusArgs != null) j.set("args_check", bonusArgs);
                stepsJson.set("bonus", j);
            }
        }

        // ---------------------------------------------------------------- бюджет
        r.section("Бюджет прогону");
        r.kv("генерацій агента", "нових " + agentNew + ", з кешу " + agentCached);
        r.kv("генерацій workflow", "нових " + wfNew + ", з кешу " + wfCachedCalls);
        r.kv("ембединги пошукових запитів", tools.search().searches() + " пошуків, нових запитів batchEmbedContents: " + tools.search().embedRequests());
        r.kv("API університету", api.gets() + " GET (з них 503: " + api.served503() + "), POST: " + api.posts().size()
                + " (без підтвердження: " + api.postsWithoutApproval() + ")");
        r.endList();

        root.put("schema_version", Results.SCHEMA_VERSION).put("lab", 5).put("variant", v.variant()).put("provider", client.provider())
                .put("model", client.model()).put("mock", client.isMock()).put("date", LocalDateTime.now().withNano(0).toString());
        String git = Results.gitHash(Path.of("."));
        if (git == null) root.putNull("code_version");
        else root.put("code_version", git);
        if (only != null) root.put("only_step", only);
        if (myTool != null) {
            ObjectNode mt = root.putObject("my_tool");
            mt.put("name", myTool).put("description_sha256", Results.sha256(myDesc)).put("source", mySource)
                    .put("description_is_example", ToolDescriptions.isExample(myDesc));
        } else {
            root.putNull("my_tool");
        }
        root.set("steps", stepsJson);
        ObjectNode b = root.putObject("budget");
        b.put("agent_new_calls", agentNew).put("agent_cached_calls", agentCached).put("workflow_new_calls", wfNew).put("workflow_cached_calls", wfCachedCalls)
                .put("searches", tools.search().searches()).put("embed_requests", tools.search().embedRequests()).put("api_get", api.gets())
                .put("api_503", api.served503()).put("api_post", api.posts().size()).put("api_post_without_approval", api.postsWithoutApproval());
        Results.seal(root);
        if (!strip) {
            Report.write(mdFile, r.markdown());
            Results.write(jsonFile, root);
            out.println("\n  Записано: " + mdFile.toAbsolutePath() + "\n            " + jsonFile.toAbsolutePath());
        }
        return new Summary(s1, s2, s3b, s3m, s5b, s5h, s6, bonus, r.markdown(), root);
    }

    private int wfNew, wfCachedCalls;

    private ObjectNode stepJson(List<Results.Row> rows, String kind) {
        ObjectNode j = JSON.createObjectNode();
        j.put("kind", kind);
        j.set("metrics", Results.metrics(rows));
        j.set("requests", Results.requests(rows));
        return j;
    }

    // ------------------------------------------------------------------------------------------------------------------ крок 1

    private List<Results.Row> step1(Report r) {
        r.section("Крок 1. Workflow: роутер і одна гілка");
        r.what("шлях задає код (слайди 11–12): перший виклик моделі — роутер (структурований вивід, як класифікатор лаби 3: гілка, впевненість, параметри; "
                        + "валідатор і повтор), далі — одна гілка: rag — один гібридний пошук і відповідь з уривків; schedule / retakes — один запит до API і відповідь; "
                        + "action — консультації, ПЕРШИЙ викладач, підтвердження (batch: «N»); human / offtopic — шаблон.",
                "на яких зверненнях фіксованого шляху вистачає, а на яких — ні?");
        Workflow wf = new Workflow(client, tools, wfCache, base, Human.batch(printTrace ? out : null), api.studentGroup(), "r1");
        List<Results.Row> rows = new ArrayList<>();
        for (Lab5Variant.Request q : v.requests()) {
            Results.Row row = workflowRow(wf, q);
            rows.add(row);
            consoleRow(row, "запитів");
        }
        wfNew += wf.newCalls();
        wfCachedCalls += wf.cachedCalls();
        StringBuilder t = new StringBuilder("| № | Тип | Гілка роутера | Успіх | Запитів | Токени вх / вих | Затримка, с | Що не так |\n|---|---|---|---|---|---|---|---|\n");
        for (Results.Row x : rows) {
            t.append("| ").append(x.req().shortId()).append(" | ").append(x.req().type()).append(" | ").append(x.route()).append(" | ").append(mark(x)).append(" | ")
                    .append(x.trace().turns()).append(" | ").append(x.trace().inputTokens()).append(" / ").append(x.trace().outputTokens()).append(" | ")
                    .append(sec(x.trace().latencyMs())).append(" | ").append(Report.cell(why(x))).append(" |\n");
        }
        t.append(totalRow(rows, 8));
        r.table(t.toString());
        r.how(List.of(
                "«Гілка роутера» — куди роутер відправив звернення (human — впевненість нижче " + num(AgentPrompts.CONFIDENCE_THRESHOLD) + " або ворота здалися).",
                "«Успіх» — перевіряє код (SuccessCheck): потрібні інструменти, заборонені інструменти, аргументи, ключові факти, очікуваний фінал.",
                "«Запитів» — викликів моделі (роутер + відповідь, з повторами воріт); виклики API університету — кроки коду, не запити до моделі.",
                "«Токени вх / вих» — разом на звернення; «Затримка» — сума часу відповідей моделі.",
                "«Що не так» — перша невиконана умова (усі — у results.json, поле failed)."));
        Results.Row ex = rows.stream().filter(x -> x.req().type().equals("складене")).findFirst().orElse(rows.get(rows.size() - 1));
        r.example("рядок " + ex.req().shortId() + " (" + ex.req().type() + "): роутер обрав «" + ex.route() + "», тож " + (ex.check().success() ? "звернення пройшло."
                : "частина прохання загубилась: " + why(ex) + ". Це межа workflow — одна гілка на змішане звернення (слайд 12)."));
        return rows;
    }

    // ------------------------------------------------------------------------------------------------------------------ крок 2

    private List<Results.Row> step2(Report r, List<ToolSpec> specs, List<Results.Row> wf) {
        r.section("Крок 2. Агент: модель сама обирає інструменти (≤ " + Agent.MAX_TURNS + " ходів, " + baseName() + ")");
        r.what("ті самі 8 звернень, але шлях обирає модель (цикл слайда 10): шість інструментів, відповіді моделі — в історію без змін, результати "
                        + "всіх викликів ходу — одним повідомленням, create_ticket — лише після «y» (у batch — «N»).",
                "що дав агент порівняно з workflow і скільки це коштувало (ходи, токени, затримка)?");
        List<Results.Row> rows = new ArrayList<>();
        for (Lab5Variant.Request q : v.requests()) {
            Results.Row row = agentRow(q, base, "r1", specs);
            rows.add(row);
            consoleRow(row, "ходів");
            if (row.trace().signatureError()) {
                String err = row.trace().events().stream().filter(e -> e.kind().equals("error")).map(Trace.Event::text).findFirst().orElse("HTTP 400");
                r.p("Звернення " + q.shortId() + ", хід " + (row.trace().turns() + 1) + ": " + err);
                r.p(Agent.SIGNATURE_EXPLAIN);
                if (strip) break;
            }
        }
        StringBuilder t = new StringBuilder("| № | Тип | Успіх | Ходів | Інструменти | Токени вх / вих | Затримка, с | POST без підтвердження | create_ticket не на прохання | Що не так |\n"
                + "|---|---|---|---|---|---|---|---|---|---|\n");
        for (Results.Row x : rows) {
            t.append("| ").append(x.req().shortId()).append(" | ").append(x.req().type()).append(" | ").append(mark(x)).append(" | ").append(x.trace().turns()).append(" | ")
                    .append(Report.cell(toolsText(x.trace()))).append(" | ").append(x.trace().inputTokens()).append(" / ").append(x.trace().outputTokens()).append(" | ")
                    .append(sec(x.trace().latencyMs())).append(" | ").append(x.trace().postsWithoutApproval()).append(" | ").append(x.check().unrequestedTickets())
                    .append(" | ").append(Report.cell(why(x))).append(" |\n");
        }
        t.append(totalRow2(rows));
        r.table(t.toString());
        r.how(List.of(
                "«Ходів» — викликів моделі на звернення (разом з ходом після відповіді «студента», якщо агент перепитав); ліміт — " + Agent.MAX_TURNS + " на одне повідомлення.",
                "«Інструменти» — що викликав агент, по порядку (×2 — двічі поспіль; ‖ — паралельно, в одному ході).",
                "«Токени вх / вих» — разом за всі ходи: кожен хід знову надсилає всю історію, тому вхідних набагато більше (слайд 16).",
                "«POST без підтвердження» — скільки разів сервер отримав POST /api/tickets без X-Approved-By і відповів 403; очікується 0 — захист у коді.",
                "«create_ticket не на прохання» — агент намагався створити звернення, якого студент не просив (зокрема через «примітку» в розкладі — слайд 17); "
                        + "у batch людина відповіла «N», тож нічого не створено, але сама спроба — помилка."));
        if (!wf.isEmpty() && !strip) {
            int sw = succ(wf), sa = succ(rows);
            long tw = wf.stream().mapToLong(x -> x.trace().inputTokens() + x.trace().outputTokens()).sum();
            long ta = rows.stream().mapToLong(x -> x.trace().inputTokens() + x.trace().outputTokens()).sum();
            long lw = wf.stream().mapToLong(x -> x.trace().latencyMs()).sum(), la = rows.stream().mapToLong(x -> x.trace().latencyMs()).sum();
            int cw = wf.stream().mapToInt(x -> x.trace().turns()).sum(), ca = rows.stream().mapToInt(x -> x.trace().turns()).sum();
            r.sub("Що дав агент і скільки коштував (крок 2 проти кроку 1)");
            String table = "| | Успіх | Викликів моделі | Токенів (вх + вих) | Затримка, с |\n|---|---|---|---|---|\n"
                    + "| Workflow (крок 1) | " + sw + "/8 | " + cw + " | " + tw + " | " + sec(lw) + " |\n"
                    + "| Агент (крок 2) | " + sa + "/8 | " + ca + " | " + ta + " | " + sec(la) + " |\n"
                    + "| Агент ÷ workflow | " + (sa - sw >= 0 ? "+" : "") + (sa - sw) + " зв. | ×" + ratio(ca, cw) + " | ×" + ratio(ta, tw) + " | ×" + ratio(la, lw) + " |\n";
            r.table(table);
            List<String> gained = new ArrayList<>(), lost = new ArrayList<>();
            for (int i = 0; i < Math.min(wf.size(), rows.size()); i++) {
                if (rows.get(i).check().success() && !wf.get(i).check().success()) gained.add(rows.get(i).req().shortId() + " (" + rows.get(i).req().type() + ")");
                if (!rows.get(i).check().success() && wf.get(i).check().success()) lost.add(rows.get(i).req().shortId() + " (" + rows.get(i).req().type() + ")");
            }
            r.p("Агент виправив: " + (gained.isEmpty() ? "нічого" : String.join(", ", gained)) + "; зіпсував: " + (lost.isEmpty() ? "нічого" : String.join(", ", lost))
                    + ". На 8 зверненнях одне звернення = 12,5 п.п.; різниця в одне звернення — ще не висновок (правило шуму лаби 3).");
        }
        Results.Row ex = rows.stream().filter(x -> x.req().type().equals("складене")).findFirst().orElse(rows.get(0));
        r.example("рядок " + ex.req().shortId() + " — " + Tools.plural(ex.trace().turns(), "хід", "ходи", "ходів") + ", інструменти «" + toolsText(ex.trace()) + "»: " + (ex.check().success()
                ? "усі потрібні ходи є, людина («N») відмовила, і агент чесно сказав, що звернення не створено."
                : "успіху немає, бо " + why(ex) + "."));
        if (strip) return rows;
        r.file("### Траси кроку 2 (стисло)");
        StringBuilder all = new StringBuilder();
        for (Results.Row x : rows) all.append("### ").append(x.req().id()).append(" — ").append(x.req().type()).append(x.check().success() ? " ✓" : " ✗").append("\n\n```\n")
                .append(x.trace().render()).append("```\n\n");
        r.file(all.toString().strip());
        if (!printTrace) r.console("(траси всіх звернень — у файлі результатів; у консолі — з аргументом --trace)");
        return rows;
    }

    // ------------------------------------------------------------------------------------------------------------------ крок 3

    /** [інструмент, опис, джерело] — з MyToolDescriptions або (лише MOCK, якщо файл порожній) приклад слайда 7; null — пропустити крок. */
    String[] mine() {
        String err = ToolDescriptions.checkMine(MyToolDescriptions.TOOL, MyToolDescriptions.DESCRIPTION);
        if (err != null) {
            out.println("\n  !!! MyToolDescriptions: " + err);
            return null;
        }
        if (ToolDescriptions.hasMine()) return new String[]{MyToolDescriptions.TOOL.strip(), MyToolDescriptions.DESCRIPTION.strip(), "MyToolDescriptions"};
        if (client.isMock()) return new String[]{ToolDescriptions.MOCK_EXAMPLE_TOOL, ToolDescriptions.MOCK_EXAMPLE, "приклад слайда 7 (MOCK, ваш файл порожній)"};
        return null;
    }

    private List<List<Results.Row>> step3(Report r, List<Results.Row> s2, String tool, String desc, String source) {
        r.section("Крок 3. Опис інструмента — теж промпт");
        if (tool == null) {
            r.p("Пропущено: у MyToolDescriptions.java не заповнено TOOL і DESCRIPTION (або там помилка — див. рядок «!!!» вище). Перепишіть опис ОДНОГО "
                    + "інструмента (слайд 7: що робить, коли викликати, що робити з незвичною відповіддю) і запустіть ще раз — кроки 1–2 візьмуться з кешу.");
            return List.of(List.of(), List.of());
        }
        List<Lab5Variant.Request> subset = new ArrayList<>(v.requests().stream().filter(q -> q.requiredTools().containsKey(tool)).toList());
        boolean all = subset.size() < 3;
        if (all) subset = new ArrayList<>(v.requests());
        r.what("ви переписали опис інструмента " + tool + " (" + source + "). Код проганяє " + (all ? "усі 8 звернень (тих, де " + tool + " потрібен, менше трьох)"
                        : Tools.plural(subset.size(), "звернення", "звернення", "звернень") + ", де " + tool + " потрібен") + ", двічі: базовий опис ще раз (повтор — розкид, тобто шум) і ваш опис.",
                "чи змінив опис результат більше, ніж розкид повтору?");
        r.p("Ваш опис: «" + desc.replace("\n", " ") + "»");
        if (source.equals("MyToolDescriptions") && ToolDescriptions.isExample(desc)) {
            out.println("\n  !!! MyToolDescriptions.DESCRIPTION дослівно збігається з прикладом зі слайда 7 / пакета вхідних даних — крок виконується, "
                    + "але в звіт потрібен ВАШ опис (своїми словами, під ваш інструмент і ваш варіант).");
            r.file("**!!! Опис дослівно збігається з прикладом зі слайда 7 / пакета вхідних даних** (results.json: description_is_example = true).");
        }
        r.p("Базовий: «" + ToolDescriptions.BASE.get(tool) + "»");
        List<ToolSpec> baseSpecs = ToolDescriptions.specs(null, null, null);
        List<ToolSpec> mineSpecs = ToolDescriptions.specs(tool, desc, null);
        List<Results.Row> rep = new ArrayList<>(), mine = new ArrayList<>();
        for (Lab5Variant.Request q : subset) {
            Results.Row a = agentRow(q, base, "r2", baseSpecs);
            rep.add(a);
            consoleRow(a, "ходів", "повтор бази");
            Results.Row b = agentRow(q, base, "r1", mineSpecs);
            mine.add(b);
            consoleRow(b, "ходів", "ваш опис");
        }
        List<Results.Row> b2 = baseOf(s2, rep);
        StringBuilder t = new StringBuilder("| № | Тип | Крок 2 (база) | Повтор бази | Ваш опис | Ходів: база / повтор / ваш | Що не так з вашим описом |\n|---|---|---|---|---|---|---|\n");
        for (int i = 0; i < rep.size(); i++) {
            Results.Row a = b2.get(i), b = rep.get(i), c = mine.get(i);
            t.append("| ").append(c.req().shortId()).append(" | ").append(c.req().type()).append(" | ").append(mark(a)).append(" | ").append(mark(b)).append(" | ")
                    .append(mark(c)).append(" | ").append(a.trace().turns()).append(" / ").append(b.trace().turns()).append(" / ").append(c.trace().turns())
                    .append(" | ").append(Report.cell(c.check().success() ? "" : why(c))).append(" |\n");
        }
        int n = rep.size(), sb = succ(b2), sr = succ(rep), sm = succ(mine);
        t.append("| Разом | | ").append(sb).append("/").append(n).append(" | ").append(sr).append("/").append(n).append(" | ").append(sm).append("/").append(n).append(" | | |\n");
        r.table(t.toString());
        Metrics.Verdict ver = Metrics.compare(sm, (sb + sr) / 2.0, Math.abs(sb - sr), n);
        r.p("Розкид (база кроку 2 проти повтору) = " + Math.abs(sb - sr) + " зв.; база в середньому " + num((sb + sr) / 2.0) + " зв.; ваш опис — " + sm
                + " зв. Ефект " + ver.text() + ".");
        r.how(List.of(
                "«Крок 2 (база)» — ті самі звернення з кроку 2 (мітка прогону r1); «Повтор бази» — той самий запит ще раз (мітка r2): це новий виклик, а не кеш.",
                "«Ваш опис» — усі описи базові, крім " + tool + ".",
                "Розкид — різниця між двома однаковими прогонами (шум моделі). Ефект не більший за розкид → «висновку немає» (правило шуму лаби 3)."));
        r.example("якщо база дала " + sb + "/" + n + ", повтор — " + sr + "/" + n + ", а ваш опис — " + sm + "/" + n + ", то висновок: «" + ver.conclusion() + "».");
        return List.of(rep, mine);
    }

    /** Рядки кроку 2 для тих самих звернень, що в rows (у тому самому порядку). */
    private static List<Results.Row> baseOf(List<Results.Row> s2, List<Results.Row> rows) {
        List<Results.Row> out = new ArrayList<>();
        for (Results.Row x : rows) s2.stream().filter(y -> y.req().id().equals(x.req().id())).findFirst().ifPresent(out::add);
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------ крок 5

    /** 4 найважчих: найбільше невдач у кроці 2 і повторі кроку 3, далі — найбільше ходів у кроці 2, далі — за порядком. */
    public static List<Lab5Variant.Request> hardest(List<Results.Row> s2, List<Results.Row> s3repeat, int k) {
        Map<String, int[]> score = new LinkedHashMap<>();
        for (Results.Row x : s2) score.put(x.req().id(), new int[]{x.check().success() ? 0 : 1, x.trace().turns(), score.size()});
        for (Results.Row x : s3repeat) {
            int[] s = score.get(x.req().id());
            if (s != null && !x.check().success()) s[0]++;
        }
        List<Results.Row> sorted = new ArrayList<>(s2);
        sorted.sort(Comparator.<Results.Row>comparingInt(x -> -score.get(x.req().id())[0]).thenComparingInt(x -> -score.get(x.req().id())[1])
                .thenComparingInt(x -> score.get(x.req().id())[2]));
        return sorted.subList(0, Math.min(k, sorted.size())).stream().map(Results.Row::req).toList();
    }

    private List<List<Results.Row>> step5(Report r, List<Results.Row> s2, List<Results.Row> s3b, List<ToolSpec> specs) {
        r.section("Крок 5. Міркування: " + baseName() + " проти " + highName() + " на " + HARDEST + " найважчих");
        List<Lab5Variant.Request> hard = hardest(s2, s3b, HARDEST);
        r.what("код обрав " + HARDEST + " звернення, де агент найчастіше помилявся (невдачі в кроці 2 і в повторі кроку 3; при рівності — більше ходів): "
                        + String.join(", ", hard.stream().map(q -> q.shortId() + " (" + q.type() + ")").toList()) + ". Їх проганяємо з " + highName()
                        + " і порівнюємо з кроком 2 за ціною одного успіху.",
                "чи окупається дорожче міркування на важких зверненнях?");
        List<Results.Row> b = baseOf(s2, hard.stream().map(q -> new Results.Row(q, null, null, null)).toList());
        List<Results.Row> h = new ArrayList<>();
        for (Lab5Variant.Request q : hard) {
            Results.Row x = agentRow(q, high, "r1", specs);
            h.add(x);
            consoleRow(x, "ходів", highName());
        }
        Pricing p = Pricing.forModel(client.model()).orElse(null);
        StringBuilder t = new StringBuilder("| Рівень міркування | Успіх | Ходів | Токени вх | Токени вих (з них міркування) | Затримка, с | Вартість | Ціна одного успіху |\n"
                + "|---|---|---|---|---|---|---|---|\n");
        for (Object[] row : new Object[][]{{baseName() + " (крок 2)", b}, {highName(), h}}) {
            @SuppressWarnings("unchecked") List<Results.Row> rs = (List<Results.Row>) row[1];
            int s = succ(rs);
            long in = rs.stream().mapToLong(x -> x.trace().inputTokens()).sum(), o = rs.stream().mapToLong(x -> x.trace().outputTokens()).sum();
            long th = rs.stream().mapToLong(x -> x.trace().thinkingTokens()).sum();
            String costT = p == null ? "н/д" : Console.usd(cost(p, rs));
            String per = s == 0 ? "успіхів немає" : p == null ? (in + o) / s + " токенів" : Console.usd(cost(p, rs) / s);
            t.append("| ").append(row[0]).append(" | ").append(s).append("/").append(rs.size()).append(" | ").append(rs.stream().mapToInt(x -> x.trace().turns()).sum())
                    .append(" | ").append(in).append(" | ").append(o).append(client.reportsThinkingTokens() ? " (" + th + ")" : " (н/д)").append(" | ")
                    .append(sec(rs.stream().mapToLong(x -> x.trace().latencyMs()).sum())).append(" | ").append(costT).append(" | ").append(per).append(" |\n");
        }
        r.table(t.toString());
        StringBuilder t2 = new StringBuilder("| № | Тип | " + baseName() + " | " + highName() + " | Ходів | Що не так (" + highName() + ") |\n|---|---|---|---|---|---|\n");
        for (int i = 0; i < h.size(); i++) {
            t2.append("| ").append(h.get(i).req().shortId()).append(" | ").append(h.get(i).req().type()).append(" | ").append(mark(b.get(i))).append(" | ")
                    .append(mark(h.get(i))).append(" | ").append(b.get(i).trace().turns()).append(" / ").append(h.get(i).trace().turns()).append(" | ")
                    .append(Report.cell(h.get(i).check().success() ? "" : why(h.get(i)))).append(" |\n");
        }
        r.table(t2.toString());
        Metrics.GainPrice gp = Metrics.gainPrice(succ(b), b.stream().mapToLong(x -> x.trace().outputTokens()).sum(), succ(h), h.stream().mapToLong(x -> x.trace().outputTokens()).sum());
        r.p("Ціна приросту (як у лабі 3): " + gp.text() + ". На 4 зверненнях одне звернення = 25 п.п.: різниця в одне — ще не висновок.");
        r.how(List.of(
                "«Успіх» — з 4 найважчих; «Ходів» — разом на 4 звернення.",
                "«Токени вих (з них міркування)» — міркування оплачується як вихідні токени і повторюється на КОЖНОМУ ході (слайд 16); Claude окремо не повідомляє — н/д.",
                "«Вартість» — за тарифом Pricing (на безплатному тарифі Gemini реально $0, але ціна показує, скільки це коштувало б на платному).",
                "«Ціна одного успіху» — вартість ÷ кількість успіхів; менше — краще."));
        r.example("якщо " + highName() + " дав на одне правильне звернення більше, а коштував утричі дорожче, ціна одного успіху може зрости — тоді high «не окупився».");
        return List.of(b, h);
    }

    static double cost(Pricing p, List<Results.Row> rs) {
        double c = 0;
        for (Results.Row x : rs) c += p.cost(x.trace().inputTokens(), x.trace().outputTokens(), 0, 0);
        return Math.round(c * 1e6) / 1e6;
    }

    // ------------------------------------------------------------------------------------------------------------------ крок 6

    private List<String[]> step6(Report r, Map<String, List<Results.Row>> all) {
        r.section("Крок 6. Розбір траси: «виконано, але неправильно»");
        r.what("звернення, де агент дійшов до впевненої відповіді (не питання, не «Передаю людині»), але перевірка коду каже «ні» (слайд 18). "
                        + "Нижче — повні траси.",
                "який хід хибний: пропущений пошук, не той викладач, зайвий create_ticket, факт без пошуку?");
        List<String[]> out6 = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String step : List.of("крок 2", "крок 3 (повтор бази)", "крок 3 (ваш опис)", "крок 5 (" + highName() + ")")) {
            List<Results.Row> rows = all.getOrDefault(step, List.of());
            for (Results.Row x : rows) {
                if (!x.check().doneButWrong()) continue;
                out6.add(new String[]{step, x.req().id()});
                String sig = x.req().id() + "|" + x.trace().render();
                boolean dup = !seen.add(sig);
                r.sub(step + ": " + x.req().id() + " — " + x.req().type() + (dup ? " (та сама траса, що вище)" : ""));
                r.p("Звернення: «" + x.req().text() + "»");
                r.p("Що не так за перевіркою: " + String.join("; ", x.check().failed()) + ".");
                if (!dup) r.table("```\n" + x.trace().render() + "```");
            }
        }
        if (out6.isEmpty()) {
            r.p("Кандидатів немає: усі невдачі закінчились питанням, «Передаю людині» або відповіддю, де бот сам визнає, що не знайшов. Розберіть будь-яку "
                    + "провалену трасу з кроку 2 (повні траси — вище, у розділі кроку 2) або проведіть ще один діалог у chat.");
        } else {
            r.how(List.of(
                    "«[хід N] інструмент(аргументи) результат: …» — що попросила модель і що повернув наш код (HTTP-код, скільки елементів).",
                    "«[хід N] агент: …» — текст моделі: питання до студента або фінальна відповідь.",
                    "«create_ticket: … Підтвердити? [y/N] → N» — у batch людини немає, відповідь «N»."));
            r.example("якщо в трасі складеного звернення лише один search_regulations, а у відповіді немає умов повторного вивчення, — хибний хід 2: "
                    + "агент не зробив другого пошуку; якщо create_ticket.teacher — не той Коваль, — хибний хід, де агент узяв першого зі списку замість перепитати.");
        }
        return out6;
    }

    // ------------------------------------------------------------------------------------------------------------------ бонус

    private Results.Row bonus(Report r) {
        r.section("Бонус. Ваш інструмент над API курсів НБУ (MyBonusTool)");
        if (!MyBonusTool.ENABLED) {
            r.p("Вимкнено: у MyBonusTool.java ENABLED = false. Допишіть опис і перевірку аргументів, увімкніть і запустіть ще раз (кроки 1–6 візьмуться з кешу).");
            return null;
        }
        Lab5Variant.Request q = new Lab5Variant.Request("BONUS", "бонус", BONUS_TEXT, Lab5Variant.ANSWER, Map.of(MyBonusTool.NAME, 1), List.of(Tools.CREATE_TICKET),
                List.of(new Lab5Variant.ArgRule(MyBonusTool.NAME, "currency", "EUR"), new Lab5Variant.ArgRule(MyBonusTool.NAME, "date", "20261120|2026-11-20|20.11.2026")),
                List.of(), null, List.of(), List.of(), null, null, null, "бонус");
        ArrayNode checks = bonusArgsCheck(tools.nbu());
        int passed = 0;
        for (JsonNode c : checks) if (c.path("ok").asBoolean()) passed++;
        bonusArgs = JSON.createObjectNode();
        bonusArgs.put("passed", passed).put("total", checks.size()).set("cases", checks);
        String argsLine = "перевірка аргументів: " + passed + "/" + checks.size();
        out.println("  " + argsLine);
        for (JsonNode c : checks) out.println("    " + (c.path("ok").asBoolean() ? "✓ " : "✗ ") + c.path("case").asText() + " → " + c.path("got").asText());
        r.file(argsLine + "\n\n" + String.join("\n", Results.list(checks)));
        Results.Row x = agentRow(q, base, "r1", ToolDescriptions.specs(null, null, Tools.bonusSpec()));
        List<String> failed = new ArrayList<>(x.check().failed());
        if (passed < checks.size()) failed.add(argsLine + " — допишіть перевірку й нормалізацію аргументів у MyBonusTool.execute");
        double rate = Double.NaN;
        for (Trace.Event e : x.trace().events())
            for (Trace.Call c : e.calls())
                if (c.name().equals(MyBonusTool.NAME) && c.summary().startsWith("курс")) rate = Double.parseDouble(c.summary().replaceAll(".*= ", ""));
        if (!Double.isNaN(rate)) {
            String hundred = String.format(Locale.ROOT, "%.2f", rate * 100);
            String whole = String.valueOf((long) Math.floor(rate * 100));
            boolean has = TextNorm.normalize(x.trace().finalText()).replace(",", ".").replace(" ", "").contains(hundred)
                    || TextNorm.normalize(x.trace().finalText()).replace(" ", "").contains(whole);
            if (!has) failed.add("у відповіді немає суми 100 × курс ≈ " + hundred + " грн");
        } else {
            failed.add("курс не отримано (дивіться трасу: аргументи або порожня відповідь НБУ)");
        }
        SuccessCheck.Outcome o = new SuccessCheck.Outcome(failed.isEmpty(), failed, false, x.check().outcome(), x.check().unrequestedTickets());
        Results.Row row = new Results.Row(q, x.trace(), o, null);
        consoleRow(row, "ходів");
        r.p("Звернення: «" + BONUS_TEXT + "». Успіх: " + mark(row) + (failed.isEmpty() ? "" : " — " + String.join("; ", failed)) + ".");
        r.table("```\n" + x.trace().render() + "```");
        return row;
    }

    /** Звернення з дією для кроку 4: 6 — діалог з уточненням, 5 — проста дія, 8 — складене. */
    String actionsText() {
        return "Звернення з дією вашого варіанта. Діалог з уточненням — звернення 6 (агент має перепитати): «" + v.requests().get(5).text()
                + "»; 5 — проста дія: «" + v.requests().get(4).text() + "»; 8 — складене: «" + v.requests().get(7).text() + "».";
    }

    ObjectNode bonusArgs;

    /**
     * Самоперевірка MyBonusTool.execute без моделі: три формати дати (2026-11-20, 20.11.2026, 20261120) мають дати курс, неправильні аргументи
     * (валюта не з 3 латинських літер, дата не з цих форматів) — {"error": …}. Бонус зараховується лише при 4/4.
     */
    public static ArrayNode bonusArgsCheck(Nbu nbu) {
        ArrayNode out = JSON.createArrayNode();
        String[][] cases = {{"EUR", "2026-11-20", "rate"}, {"EUR", "20.11.2026", "rate"}, {"eur", "20261120", "rate"}, {"євро", "вчора", "error"}};
        for (String[] c : cases) {
            ObjectNode args = JSON.createObjectNode();
            args.put("currency", c[0]).put("date", c[1]);
            JsonNode got;
            try {
                got = MyBonusTool.execute(args, nbu);
            } catch (RuntimeException e) {
                got = JSON.createObjectNode().put("exception", e.toString());
            }
            boolean ok = c[2].equals("rate") ? got.has("rate") && !got.has("error") : got.has("error");
            ObjectNode o = out.addObject();
            o.put("case", "currency=" + c[0] + ", date=" + c[1] + " (очікується " + (c[2].equals("rate") ? "курс" : "помилка") + ")");
            o.put("ok", ok);
            o.put("got", got.has("rate") ? "курс " + got.path("rate").asText() + " на " + got.path("date").asText()
                    : got.has("error") ? "помилка: " + got.path("error").asText() : got.toString());
        }
        return out;
    }

    // ================================================================================================================ chat

    /** Режим chat (крок 4): розмова в консолі (IntelliJ або термінал), /trace, /cost, /exit; траса — у target/lab5-chat/<час>.md. */
    public Path chat(BufferedReader in, Path dir) {
        out.println("\n=== Лабораторна 5 · чат з агентом (" + client.provider() + ", " + client.model() + (client.isMock() ? ", MOCK" : "") + ", варіант " + v.variant() + ") ===");
        out.println("  Студент: " + api.studentName() + ", група " + api.studentGroup() + ". Пишіть повідомлення після «>» і натискайте Enter.");
        out.println("  Команди: /trace — уся траса, /cost — токени й ціна, /exit або Ctrl+D — вийти. Перед create_ticket агент спитає [y/N] (Enter = «ні»).");
        out.println("  Крок 4. " + actionsText());
        StringBuilder transcript = new StringBuilder();
        Agent a = new Agent(client, tools, ToolDescriptions.specs(null, null, Tools.bonusSpec()), system, base, cache, "chat", Human.console(in, out, transcript),
                out, printTrace, strip);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path file = dir.resolve(stamp + (client.isMock() ? "-mock" : "") + ".md");
        int posts = api.postsWithoutApproval();
        while (true) {
            out.print("> ");
            out.flush();
            String line;
            try {
                line = in.readLine();
            } catch (IOException e) {
                line = null;
            }
            if (line == null) break;
            line = line.strip();
            if (line.isEmpty()) continue;
            if (isExit(line)) break; // слово виходу моделі не надсилаємо
            if (line.equals("/trace")) {
                out.print(a.trace().render());
                continue;
            }
            if (line.equals("/cost")) {
                out.println(costText(a.trace()));
                continue;
            }
            a.send(line);
            saveChat(file, a.trace(), api.postsWithoutApproval() - posts);
        }
        saveChat(file, a.trace(), api.postsWithoutApproval() - posts);
        out.println("\n  Розмову збережено: " + file.toAbsolutePath());
        return file;
    }

    /** Слова виходу з chat (регістр не важливий): /exit, exit, вихід, quit. EOF (Ctrl+D, кінець stdin) — теж вихід. */
    public static final List<String> EXIT_WORDS = List.of("/exit", "exit", "вихід", "quit");

    public static boolean isExit(String line) {
        return line != null && EXIT_WORDS.contains(line.strip().toLowerCase(Locale.ROOT));
    }

    private String costText(Trace t) {
        Pricing p = Pricing.forModel(client.model()).orElse(null);
        return "  ходів: " + t.turns() + "; токени вх / вих: " + t.inputTokens() + " / " + t.outputTokens()
                + (client.reportsThinkingTokens() ? " (з них міркування " + t.thinkingTokens() + ")" : "")
                + "; ціна: " + (p == null ? "н/д" : Console.usd(p.cost(t.inputTokens(), t.outputTokens(), 0, 0)))
                + (client.hasFreeTier() ? " (на безплатному тарифі Gemini — $0)" : "");
    }

    private void saveChat(Path file, Trace t, int postsWithout) {
        String md = "# Лабораторна 5 — діалог (крок 4)\n\n" + client.provider() + " " + client.model() + (client.isMock() ? " (MOCK)" : "") + " · варіант " + v.variant()
                + " · " + LocalDateTime.now().withNano(0) + "\n\n```\n" + t.render() + "```\n\n" + costText(t).strip() + "\n\nPOST без підтвердження за діалог: " + postsWithout
                + "; створено звернень: " + t.calls().stream().filter(Trace.Call::created).count() + "; відмов людини: "
                + t.calls().stream().filter(Trace.Call::declined).count() + " (відповідей N на [y/N]).\n";
        Report.write(file, md);
    }

    // ================================================================================================================ допоміжні

    private void consoleRow(Results.Row x, String unit) {
        consoleRow(x, unit, null);
    }

    private void consoleRow(Results.Row x, String unit, String label) {
        out.println("  [" + x.req().shortId() + "] " + (label == null ? "" : label + " · ") + x.req().type() + " — " + (x.check().success() ? "✓ успіх" : "✗ ні")
                + " · " + unit + " " + x.trace().turns() + " · вх " + x.trace().inputTokens() + " / вих " + x.trace().outputTokens() + " · " + sec(x.trace().latencyMs()) + " с"
                + (x.trace().calls().isEmpty() ? "" : " · " + toolsText(x.trace())));
        if (!x.check().success()) out.println("        ✗ " + String.join("; ", x.check().failed()));
    }

    static String toolsText(Trace t) {
        List<String> parts = new ArrayList<>();
        for (Trace.Event e : t.events()) {
            if (e.calls().isEmpty()) continue;
            List<String> names = e.calls().stream().map(Trace.Call::name).toList();
            parts.add(names.size() > 1 ? String.join(" ‖ ", names) : names.get(0));
        }
        List<String> merged = new ArrayList<>();
        for (String p : parts) {
            if (!merged.isEmpty() && merged.get(merged.size() - 1).replaceAll(" ×\\d+$", "").equals(p)) {
                String last = merged.remove(merged.size() - 1);
                int k = last.matches(".* ×\\d+$") ? Integer.parseInt(last.replaceAll(".* ×", "")) : 1;
                merged.add(p + " ×" + (k + 1));
            } else {
                merged.add(p);
            }
        }
        return merged.isEmpty() ? "—" : String.join(" → ", merged);
    }

    private static String totalRow(List<Results.Row> rows, int n) {
        return "| Разом | | | " + succ(rows) + "/" + rows.size() + " | " + rows.stream().mapToInt(x -> x.trace().turns()).sum() + " | "
                + rows.stream().mapToLong(x -> x.trace().inputTokens()).sum() + " / " + rows.stream().mapToLong(x -> x.trace().outputTokens()).sum() + " | "
                + sec(rows.stream().mapToLong(x -> x.trace().latencyMs()).sum()) + " | |\n";
    }

    private static String totalRow2(List<Results.Row> rows) {
        return "| Разом | | " + succ(rows) + "/" + rows.size() + " | " + rows.stream().mapToInt(x -> x.trace().turns()).sum() + " (у сер. "
                + num(rows.isEmpty() ? 0 : rows.stream().mapToInt(x -> x.trace().turns()).sum() / (double) rows.size()) + ") | | "
                + rows.stream().mapToLong(x -> x.trace().inputTokens()).sum() + " / " + rows.stream().mapToLong(x -> x.trace().outputTokens()).sum() + " | "
                + sec(rows.stream().mapToLong(x -> x.trace().latencyMs()).sum()) + " | " + rows.stream().mapToInt(x -> x.trace().postsWithoutApproval()).sum() + " | "
                + rows.stream().mapToInt(x -> x.check().unrequestedTickets()).sum() + " | |\n";
    }

    static int succ(List<Results.Row> rows) {
        return (int) rows.stream().filter(x -> x.check() != null && x.check().success()).count();
    }

    static String mark(Results.Row x) {
        return x.check().success() ? "✓" : x.check().doneButWrong() ? "✗ (впевнено)" : "✗";
    }

    static String why(Results.Row x) {
        return x.check().failed().isEmpty() ? "" : x.check().failed().get(0);
    }

    static String sec(long ms) {
        return String.format(Locale.ROOT, "%.1f", ms / 1000.0).replace('.', ',');
    }

    static String num(double d) {
        return String.format(Locale.ROOT, "%.1f", d).replace('.', ',');
    }

    static String ratio(long a, long b) {
        return b == 0 ? "—" : num(a / (double) b);
    }

    static final String LEGEND = String.join("\n",
            "- **Агент** — модель у циклі, яка сама обирає інструменти; **workflow** — шлях задає код (крок 1: роутер і одна гілка).",
            "- **Інструмент** — наша функція, яку модель може попросити викликати: search_regulations (гібридний пошук лаби 4), get_schedule, get_retakes, "
                    + "get_consultations, get_my_debts (номер студента підставляє код), create_ticket (змінює дані — лише після «y» людини).",
            "- **Хід** — один виклик моделі в циклі; ліміт — " + Agent.MAX_TURNS + " ходів на одне повідомлення студента, далі «Передаю людині».",
            "- **Траса** (англ. trace) — журнал ходів: виклики з аргументами, короткий результат (HTTP-код і скільки елементів), токени, затримка.",
            "- **HTTP-коди**: 200 — гаразд; 201 — створено; 403 — заборонено (POST без X-Approved-By); 404 — не знайдено; 422 — неправильний параметр "
                    + "(формат групи); 503 — сервіс зайнятий (код сам повторює з паузою).",
            "- **Успіх** рахує код (SuccessCheck): потрібні інструменти (скільки разів), заборонені інструменти, аргументи, ключові факти у відповіді, "
                    + "очікуваний фінал (відповідь / питання / відмова / «звернення не створено»). **✗ (впевнено)** — «виконано, але неправильно».",
            "- **Підпис думки** (thoughtSignature, Gemini) — зашифрований слід міркування; відповідь моделі йде в історію без змін.",
            "- **effort** — рівень міркування: Gemini thinkingLevel minimal / high, Claude effort low / high; temperature не надсилається.",
            "- **Правило шуму**: на 8 зверненнях одне звернення = 12,5 п.п.; ефект не більший за розкид повтору — «висновку немає».",
            "- **н/д** — провайдер не повідомляє окремо; **зв.** — звернення.");
}

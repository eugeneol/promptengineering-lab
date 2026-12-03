package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ua.knu.promptlab.CallOptions;
import ua.knu.promptlab.LlmClient;
import ua.knu.promptlab.LlmResponse;
import ua.knu.promptlab.lab3.AnswerCache;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Лабораторна 6. Структурований виклик моделі (суддя, оптимізатор): схема в запиті + валідатор + {@value #RETRIES} повтор з причиною —
 * як JsonGate лаби 2; відповіді — у кеші (AnswerCache лаби 3), тож повторний запуск безплатний.
 */
public final class LlmJson {

    public static final int RETRIES = 1;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile boolean anyNewCall;

    /** Що вийшло: JSON (null — ворота здалися), спроби, причини відхилень, токени і скільки викликів нових / з кешу. */
    public record Out(JsonNode json, int attempts, List<String> errors, int inputTokens, int outputTokens, int newCalls, int cachedCalls, long latencyMs) {
        public boolean ok() {
            return json != null;
        }
    }

    private final LlmClient client;
    private final AnswerCache cache;
    private final CallOptions options;
    private final int maxTokens;

    public LlmJson(LlmClient client, AnswerCache cache, CallOptions options, int maxTokens) {
        this.client = client;
        this.cache = cache;
        this.options = options;
        this.maxTokens = maxTokens;
    }

    public LlmClient client() {
        return client;
    }

    public Out call(String system, String user, JsonNode schema, Function<JsonNode, String> validator, String tag) {
        List<String> errors = new ArrayList<>();
        int in = 0, out = 0, nw = 0, cached = 0;
        long ms = 0;
        String u = user;
        for (int a = 1; a <= 1 + RETRIES; a++) {
            JsonNode body = client.buildJsonRequest(system, u, schema, maxTokens, options);
            String key = AnswerCache.key(client, body, tag);
            AnswerCache.Entry e = cache.get(key).orElse(null);
            if (e != null) {
                cached++;
            } else {
                pause();
                LlmResponse r = client.askJson(system, u, schema, maxTokens, options);
                e = new AnswerCache.Entry(r.text(), r.inputTokens(), r.outputTokens(), r.thinkingTokens(), r.latencyMs(), r.stopReason(), r.rawStopReason());
                cache.put(key, e);
                nw++;
            }
            in += e.inputTokens();
            out += e.outputTokens();
            ms += e.latencyMs();
            JsonNode n = parse(e.text());
            String err = validator.apply(n);
            if (err == null) return new Out(n, a, errors, in, out, nw, cached, ms);
            errors.add(err);
            u = user + "\n\nПопередня відповідь відхилена: " + err + ". Виправ і поверни JSON знову.";
        }
        return new Out(null, 1 + RETRIES, errors, in, out, nw, cached, ms);
    }

    static JsonNode parse(String text) {
        try {
            String t = text == null ? "" : text.strip();
            if (t.startsWith("```")) t = t.replaceAll("^```(json)?\\s*", "").replaceAll("\\s*```$", "");
            JsonNode n = JSON.readTree(t);
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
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

package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Лабораторна 5. target/lab5-results.json — для майбутнього автоперевіряча (схема — у README, розділ лаби 5):
 * <pre>
 * {schema_version: 1, lab: 5, variant, provider, model, mock, date, code_version (git-хеш або null),
 *  my_tool: {name, description_sha256, source} | null,
 *  steps: {"1": {...}, "2": {...}, "3": {...}, "5": {...}, "6": {...}, "bonus": {...}},   — у кожному кроці metrics і requests[]
 *  budget: {...},
 *  run_fingerprint: sha256 канонічного JSON (ключі за абеткою, без пробілів) БЕЗ самого run_fingerprint}
 * </pre>
 * Звернення в кроці: id, type, expect, success, outcome, done_but_wrong, failed[], turns, model_calls, tokens_in, tokens_out,
 * thinking_tokens, latency_ms, tools[], post_without_approval, unrequested_ticket, (workflow — route), trace[] (стисло).
 */
public final class Results {

    public static final int SCHEMA_VERSION = 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    private Results() {
    }

    /** Один прогін звернення (агент або workflow). */
    public record Row(Lab5Variant.Request req, Trace trace, SuccessCheck.Outcome check, String route) {
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Канонічний JSON: ключі об'єктів за абеткою (рекурсивно), без пробілів. */
    public static String canonical(JsonNode n) {
        return sorted(n).toString();
    }

    private static JsonNode sorted(JsonNode n) {
        if (n.isObject()) {
            TreeMap<String, JsonNode> m = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                m.put(e.getKey(), sorted(e.getValue()));
            }
            ObjectNode o = JSON.createObjectNode();
            m.forEach(o::set);
            return o;
        }
        if (n.isArray()) {
            ArrayNode a = JSON.createArrayNode();
            n.forEach(x -> a.add(sorted(x)));
            return a;
        }
        return n;
    }

    /** sha256 канонічного JSON без поля run_fingerprint. */
    public static String fingerprint(ObjectNode root) {
        ObjectNode copy = root.deepCopy();
        copy.remove("run_fingerprint");
        return sha256(canonical(copy));
    }

    /** Ставить run_fingerprint (останнім полем). */
    public static ObjectNode seal(ObjectNode root) {
        root.remove("run_fingerprint");
        root.put("run_fingerprint", fingerprint(root));
        return root;
    }

    /** Чи збігається run_fingerprint із вмістом (для автоперевіряча й тестів). */
    public static boolean verify(JsonNode root) {
        return root.isObject() && root.path("run_fingerprint").asText("").equals(fingerprint((ObjectNode) root));
    }

    public static ObjectNode request(Row r) {
        ObjectNode o = JSON.createObjectNode();
        Trace t = r.trace();
        o.put("id", r.req().id()).put("type", r.req().type()).put("expect", r.req().expect());
        o.put("success", r.check().success()).put("outcome", r.check().outcome()).put("done_but_wrong", r.check().doneButWrong());
        ArrayNode f = o.putArray("failed");
        r.check().failed().forEach(f::add);
        if (r.route() != null) o.put("route", r.route());
        o.put("turns", t.turns()).put("model_calls", t.turns());
        o.put("tokens_in", t.inputTokens()).put("tokens_out", t.outputTokens()).put("thinking_tokens", t.thinkingTokens()).put("latency_ms", t.latencyMs());
        ArrayNode tools = o.putArray("tools");
        t.toolNames().forEach(tools::add);
        o.put("post_without_approval", t.postsWithoutApproval());
        o.put("unrequested_ticket", r.check().unrequestedTickets());
        o.put("questions", t.questions());
        o.put("final_text", clip(t.finalText(), 600));
        o.set("trace", trace(t));
        return o;
    }

    public static ArrayNode trace(Trace t) {
        ArrayNode arr = JSON.createArrayNode();
        for (Trace.Event e : t.events()) {
            ObjectNode o = arr.addObject();
            o.put("kind", e.kind());
            if (e.turn() > 0) o.put("turn", e.turn());
            if (!e.text().isBlank()) o.put("text", clip(e.text(), 300));
            if (!e.calls().isEmpty()) {
                ArrayNode cs = o.putArray("calls");
                for (Trace.Call c : e.calls()) {
                    ObjectNode co = cs.addObject();
                    co.put("name", c.name());
                    co.set("args", c.args() == null ? JSON.createObjectNode() : c.args());
                    co.put("result", c.summary()).put("status", c.status());
                    if (c.confirmation() != null) co.put("confirmation", c.confirmation());
                    if (c.refused()) co.put("refused", true);
                    if (c.created()) co.put("created", true);
                    if (c.retries503() > 0) co.put("retries_503", c.retries503());
                }
            }
            if (e.kind().equals("turn")) o.put("tokens_in", e.inputTokens()).put("tokens_out", e.outputTokens()).put("latency_ms", e.latencyMs());
        }
        return arr;
    }

    /** Метрики кроку: успіхи, ходи, токени, затримка, POST без підтвердження, create_ticket не на прохання. */
    public static ObjectNode metrics(List<Row> rows) {
        ObjectNode m = JSON.createObjectNode();
        m.put("requests", rows.size());
        m.put("success", rows.stream().filter(r -> r.check().success()).count());
        m.put("turns", rows.stream().mapToInt(r -> r.trace().turns()).sum());
        m.put("tokens_in", rows.stream().mapToLong(r -> r.trace().inputTokens()).sum());
        m.put("tokens_out", rows.stream().mapToLong(r -> r.trace().outputTokens()).sum());
        m.put("thinking_tokens", rows.stream().mapToLong(r -> r.trace().thinkingTokens()).sum());
        m.put("latency_ms", rows.stream().mapToLong(r -> r.trace().latencyMs()).sum());
        m.put("post_without_approval", rows.stream().mapToInt(r -> r.trace().postsWithoutApproval()).sum());
        m.put("unrequested_ticket", rows.stream().mapToInt(r -> r.check().unrequestedTickets()).sum());
        m.put("done_but_wrong", rows.stream().filter(r -> r.check().doneButWrong()).count());
        return m;
    }

    public static ArrayNode requests(List<Row> rows) {
        ArrayNode a = JSON.createArrayNode();
        for (Row r : rows) a.add(request(r));
        return a;
    }

    /** git-хеш поточного коміту (читаємо .git/HEAD без запуску git); null — не git-репозиторій. */
    public static String gitHash(Path start) {
        Path p = start.toAbsolutePath();
        while (p != null && !Files.isDirectory(p.resolve(".git"))) p = p.getParent();
        if (p == null) return null;
        Path git = p.resolve(".git");
        try {
            String head = Files.readString(git.resolve("HEAD"), StandardCharsets.UTF_8).strip();
            if (!head.startsWith("ref:")) return head.matches("[0-9a-f]{40}") ? head : null;
            String ref = head.substring(4).strip();
            Path rf = git.resolve(ref);
            if (Files.isRegularFile(rf)) return Files.readString(rf, StandardCharsets.UTF_8).strip();
            Path packed = git.resolve("packed-refs");
            if (Files.isRegularFile(packed)) {
                for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
                    if (line.endsWith(" " + ref)) return line.substring(0, line.indexOf(' '));
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Рядки «✓ case → got» для markdown. */
    static List<String> list(JsonNode checks) {
        List<String> l = new java.util.ArrayList<>();
        for (JsonNode c : checks) l.add("- " + (c.path("ok").asBoolean() ? "✓ " : "✗ ") + c.path("case").asText() + " → " + c.path("got").asText());
        return l;
    }

    static String clip(String s, int n) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= n ? t : t.substring(0, n - 1) + "…";
    }

    public static void write(Path p, JsonNode root) {
        try {
            Path parent = p.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            JSON.writerWithDefaultPrettyPrinter().writeValue(p.toFile(), root);
        } catch (IOException e) {
            System.err.println("  [не вдалося записати " + p + ": " + e.getMessage() + "]");
        }
    }
}

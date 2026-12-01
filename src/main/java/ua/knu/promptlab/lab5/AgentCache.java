package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.LlmClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Лабораторна 5. Кеш ходів агента на диску: {@code target/lab5-cache.json} (MOCK — {@code target/lab5-cache-mock.json}), як AnswerCache
 * лаби 3, але зберігає СИРУ відповідь API (з викликами й підписами думки), щоб повторний запуск розібрав її так само.
 *
 * <p><b>Ключ</b> = SHA-256 від: провайдер | модель | MOCK чи ні | effort | мітка прогону | усе тіло запиту (системний промпт, описи
 * інструментів, УСЯ історія). Тому повторний запуск не витрачає запитів, а зміна опису інструмента (крок 3) — новий ключ. Повтор «для шуму»
 * (крок 3) іде з іншою міткою прогону (r2) — справжній новий виклик. LAB_NO_CACHE=1 — без файлу.
 */
public final class AgentCache {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Сира відповідь API і затримка справжнього виклику. */
    public record Entry(JsonNode raw, long latencyMs) {
    }

    private final Path file;
    private final boolean disk;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private int hits, misses;

    public AgentCache(Path file, boolean disk) {
        this.file = file;
        this.disk = disk;
        if (disk && file != null && Files.isRegularFile(file)) {
            try {
                JsonNode all = JSON.readTree(file.toFile());
                Iterator<Map.Entry<String, JsonNode>> it = all.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    entries.put(e.getKey(), new Entry(e.getValue().path("raw"), e.getValue().path("latency_ms").asLong()));
                }
            } catch (IOException e) {
                // зіпсований файл — починаємо з порожнього
            }
        }
    }

    public static AgentCache fromSettings(boolean noCache, boolean mock) {
        return new AgentCache(Path.of("target", mock ? "lab5-cache-mock.json" : "lab5-cache.json"), !noCache);
    }

    /** Лише в пам'яті (тести). */
    public static AgentCache memory() {
        return new AgentCache(null, false);
    }

    public static String key(LlmClient client, String effort, String tag, JsonNode body) {
        String raw = client.provider() + "|" + client.model() + "|" + (client.isMock() ? "mock" : "real") + "|" + effort + "|" + tag + "|" + body;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Entry get(String key) {
        Entry e = entries.get(key);
        if (e != null) hits++;
        else misses++;
        return e;
    }

    public void put(String key, JsonNode raw, long latencyMs) {
        entries.put(key, new Entry(raw, latencyMs));
        if (!disk || file == null) return;
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            ObjectNode all = JSON.createObjectNode();
            entries.forEach((k, v) -> all.putObject(k).put("latency_ms", v.latencyMs()).set("raw", v.raw()));
            JSON.writeValue(file.toFile(), all);
        } catch (IOException e) {
            System.err.println("  [кеш агента не збережено: " + e.getMessage() + "]");
        }
    }

    public boolean diskEnabled() {
        return disk && file != null;
    }

    public Path file() {
        return file;
    }

    public int size() {
        return entries.size();
    }

    public int hits() {
        return hits;
    }

    public int misses() {
        return misses;
    }
}

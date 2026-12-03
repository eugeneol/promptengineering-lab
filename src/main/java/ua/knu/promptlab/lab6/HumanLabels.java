package ua.knu.promptlab.lab6;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.lab5.Results;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Лабораторна 6, крок 2а. Ви — «людина» з калібрування судді (слайд «Калібрування судді» лекції 6): консоль по черзі показує звернення, стислу трасу
 * (інструменти, аргументи, що повернули) і фінальну відповідь агента — БЕЗ вердиктів коду і судді та без ключових фактів еталону — і питає
 * «Відповідь правильна? [y/n]» (+ необов'язковий коментар).
 *
 * <p>Мітки — у {@code lab6-my-labels.json} у КОРЕНІ проєкту (цей файл ви здаєте). Якщо файл уже є і відповідь агента та сама (збігся sha256 тексту
 * відповіді), повторно не питає: така мітка має source = file (це нормально після повторного запуску). Імітація «людини» (source = mock) — ЛИШЕ в
 * режимі MOCK. У справжньому режимі закритий потік введення лишає відповіді без мітки (їх спитає наступний запуск).
 */
public final class HumanLabels {

    public static final String CONSOLE = "console", FILE = "file", MOCK = "mock";

    /** Одна мітка: y / n, коментар, sha256 відповіді, звідки (console — ви щойно; file — ваша з файлу; mock — імітація MOCK), коли поставлено. */
    public record Label(String id, String label, String comment, String answerSha256, String source, String date) {
        public boolean yes() {
            return "y".equals(label);
        }
    }

    /** Що показати людині і як вирішує «людина»-імітація (лише MOCK). */
    public record Item(String id, String question, String answer, String trace, boolean autoLabel, String autoWhy) {
        public Item(String id, String question, String answer, boolean autoLabel, String autoWhy) {
            this(id, question, answer, null, autoLabel, autoWhy);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private HumanLabels() {
    }

    /** Джерело міток одним словом для results.json: console | file | mock або «змішане» через «+». */
    public static String sourceOf(Map<String, Label> m) {
        Set<String> s = new LinkedHashSet<>();
        for (Label l : m.values()) s.add(l.source());
        return s.isEmpty() ? "—" : String.join("+", s);
    }

    public static Map<String, Label> read(Path file) {
        Map<String, Label> m = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) return m;
        try {
            for (JsonNode x : JSON.readTree(file.toFile()).path("labels")) {
                String src = x.path("source").asText(CONSOLE);
                if (src.equals("auto")) src = MOCK;
                m.put(x.path("id").asText(), new Label(x.path("id").asText(), x.path("label").asText(), x.path("comment").asText(""),
                        x.path("answer_sha256").asText(), src, x.path("date").asText("")));
            }
        } catch (IOException e) {
            // зіпсований файл — питаємо заново
        }
        return m;
    }

    public static void write(Path file, int variant, String provider, String model, Map<String, Label> labels) {
        ObjectNode root = JSON.createObjectNode();
        root.put("lab", 6).put("variant", variant).put("provider", provider).put("model", model);
        root.put("note", "Ваші мітки кроку 2а: label y — відповідь правильна, n — ні; answer_sha256 — sha256 тексту відповіді агента (якщо відповідь зміниться, "
                + "код спитає знову). source: console — ви в консолі, mock — імітація (лише MOCK); date — коли поставлено.");
        ArrayNode a = root.putArray("labels");
        for (Label l : labels.values())
            a.addObject().put("id", l.id()).put("label", l.label()).put("comment", l.comment()).put("answer_sha256", l.answerSha256())
                    .put("source", l.source().equals(FILE) ? CONSOLE : l.source()).put("date", l.date());
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), root);
        } catch (IOException e) {
            System.err.println("  [не вдалося записати " + file + ": " + e.getMessage() + "]");
        }
    }

    private static String now() {
        return LocalDateTime.now().withNano(0).toString();
    }

    /**
     * Мітки для всіх відповідей: з файлу (якщо sha256 збігся), інакше — з консолі (in); у MOCK (mock = true) — імітація. У справжньому режимі
     * закритий потік введення лишає решту відповідей без мітки. Файл перезаписується одразу після кожної нової мітки.
     */
    public static Map<String, Label> collect(List<Item> items, Path file, BufferedReader in, PrintStream out, boolean mock, int variant, String provider, String model) {
        Map<String, Label> old = read(file);
        Map<String, Label> res = new LinkedHashMap<>();
        boolean eof = false;
        int asked = 0, reused = 0, missing = 0;
        for (Item it : items) {
            String sha = Results.sha256(it.answer() == null ? "" : it.answer());
            Label prev = old.get(it.id());
            if (prev != null && prev.answerSha256().equals(sha) && (prev.label().equals("y") || prev.label().equals("n"))
                    && (mock || !MOCK.equals(prev.source()))) { // мітку імітації у справжньому режимі не беремо
                res.put(it.id(), new Label(prev.id(), prev.label(), prev.comment(), sha, MOCK.equals(prev.source()) ? MOCK : FILE, prev.date()));
                reused++;
                continue;
            }
            if (mock) {
                res.put(it.id(), new Label(it.id(), it.autoLabel() ? "y" : "n", "імітація: " + it.autoWhy(), sha, MOCK, now()));
                continue;
            }
            if (eof || in == null) {
                missing++;
                continue;
            }
            out.println();
            out.println("  ── " + it.id() + " ──────────────────────────────────────────");
            out.println("  Звернення: " + it.question());
            if (it.trace() != null) out.println("  Що робив агент:\n    · " + it.trace().replace("\n", "\n    · "));
            out.println("  Відповідь агента: " + (it.answer() == null ? "" : it.answer().replace("\n", "\n                    ")));
            String lab = null;
            while (lab == null) {
                out.print("  Відповідь правильна? [y/n] > ");
                out.flush();
                String line = readLine(in);
                if (line == null) {
                    eof = true;
                    break;
                }
                String s = line.strip().toLowerCase(Locale.ROOT);
                if (s.equals("y") || s.equals("yes") || s.equals("т") || s.equals("так")) lab = "y";
                else if (s.equals("n") || s.equals("no") || s.equals("н") || s.equals("ні")) lab = "n";
                else out.println("  Введіть y (так) або n (ні).");
            }
            if (eof) {
                out.println("\n  !!! Введення закрито — решта відповідей лишається без мітки. Запустіть «Лаба 6» ще раз з консолі IntelliJ: поставлені мітки збережено.");
                missing++;
                continue;
            }
            out.print("  Коментар (необов'язково, Enter — пропустити) > ");
            out.flush();
            String c = readLine(in);
            if (c == null) eof = true;
            res.put(it.id(), new Label(it.id(), lab, c == null ? "" : c.strip(), sha, CONSOLE, now()));
            asked++;
            Map<String, Label> merged = new LinkedHashMap<>(old);
            merged.putAll(res);
            write(file, variant, provider, model, merged);
        }
        Map<String, Label> merged = new LinkedHashMap<>(old);
        merged.putAll(res);
        write(file, variant, provider, model, merged);
        if (reused > 0) out.println("  (з файлу " + file + ": " + reused + " міток — відповіді агента не змінились; source: file)");
        if (asked > 0) out.println("  (нових міток з консолі: " + asked + "; збережено в " + file + ")");
        if (missing > 0) out.println("  !!! Без мітки: " + missing + " відповідей — згоду для них не пораховано.");
        return res;
    }

    private static String readLine(BufferedReader in) {
        try {
            return in.readLine();
        } catch (IOException e) {
            return null;
        }
    }
}

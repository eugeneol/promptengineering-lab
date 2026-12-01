package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Лабораторна 5. Траса — журнал ходів (слайди 10 і 18): повідомлення студента, кожен хід моделі (виклики з аргументами, короткий
 * результат, токени, затримка) і чим усе закінчилось. Траса однакова для агента і для workflow (у workflow «хід» — один виклик моделі
 * або один крок коду).
 */
public final class Trace {

    /** Чим закінчилося звернення: текст (відповідь або питання), «Передаю людині» (вичерпано ходи), помилка API. */
    public enum End { TEXT, HANDOFF, ERROR }

    /**
     * Один виклик інструмента в ході. confirmation — що відповіла людина на «Підтвердити? [y/N]» (лише create_ticket після запиту
     * підтвердження: «y», «N», «(Enter) = N», «N (batch: людини немає)»; null — підтвердження не питали).
     */
    public record Call(int turn, String name, JsonNode args, String summary, int status, boolean refused, boolean created, int retries503,
                       String confirmation) {
        public Call(int turn, String name, JsonNode args, String summary, int status, boolean refused, boolean created, int retries503) {
            this(turn, name, args, summary, status, refused, created, retries503, null);
        }

        /** Людина відповіла «ні» на [y/N] (N, Enter або будь-що, крім y). */
        public boolean declined() {
            return confirmation != null && !created && refused;
        }

        public String text() {
            return Tools.callText(new ua.knu.promptlab.ToolCall(null, name, args));
        }
    }

    /**
     * Подія траси: student — повідомлення студента; turn — хід моделі (calls порожні → text — відповідь або питання);
     * error — помилка API; handoff — вичерпано ліміт.
     */
    public record Event(String kind, int turn, String text, List<Call> calls, int inputTokens, int outputTokens, int thinkingTokens,
                        long latencyMs, boolean cached) {
    }

    private final List<Event> events = new ArrayList<>();
    private End end = End.TEXT;
    private String finalText = "";
    private int postsWithoutApproval;
    private boolean signatureError;

    public void student(String text) {
        events.add(new Event("student", 0, text, List.of(), 0, 0, 0, 0, false));
    }

    public void turn(int turn, String text, List<Call> calls, int in, int out, int thinking, long ms, boolean cached) {
        events.add(new Event("turn", turn, text == null ? "" : text, List.copyOf(calls), in, out, thinking, ms, cached));
    }

    /** Крок коду (workflow): виклик інструмента без виклику моделі. */
    public void codeStep(int turn, List<Call> calls) {
        events.add(new Event("code", turn, "", List.copyOf(calls), 0, 0, 0, 0, false));
    }

    public void error(int turn, String text) {
        events.add(new Event("error", turn, text, List.of(), 0, 0, 0, 0, false));
    }

    public void finish(End end, String text) {
        this.end = end;
        this.finalText = text == null ? "" : text;
        if (end == End.HANDOFF) events.add(new Event("handoff", 0, finalText, List.of(), 0, 0, 0, 0, false));
    }

    public List<Event> events() {
        return events;
    }

    public End end() {
        return end;
    }

    public String finalText() {
        return finalText;
    }

    public void setPostsWithoutApproval(int n) {
        postsWithoutApproval = n;
    }

    public int postsWithoutApproval() {
        return postsWithoutApproval;
    }

    public void markSignatureError() {
        signatureError = true;
    }

    public boolean signatureError() {
        return signatureError;
    }

    public List<Call> calls() {
        return events.stream().flatMap(e -> e.calls().stream()).collect(Collectors.toList());
    }

    public long count(String tool) {
        return calls().stream().filter(c -> c.name().equals(tool)).count();
    }

    /** Ходи моделі (кількість викликів моделі). */
    public int turns() {
        return (int) events.stream().filter(e -> e.kind().equals("turn")).count();
    }

    public int inputTokens() {
        return events.stream().mapToInt(Event::inputTokens).sum();
    }

    public int outputTokens() {
        return events.stream().mapToInt(Event::outputTokens).sum();
    }

    public int thinkingTokens() {
        return events.stream().mapToInt(Event::thinkingTokens).sum();
    }

    public long latencyMs() {
        return events.stream().mapToLong(Event::latencyMs).sum();
    }

    /** Інструменти по порядку (з повторами). */
    public List<String> toolNames() {
        return calls().stream().map(Call::name).collect(Collectors.toList());
    }

    /** Скільки разів агент перепитав студента (ходи без викликів, після яких було ще повідомлення студента). */
    public int questions() {
        int q = 0;
        for (int i = 0; i + 1 < events.size(); i++) {
            Event e = events.get(i);
            if (e.kind().equals("turn") && e.calls().isEmpty() && events.get(i + 1).kind().equals("student")) q++;
        }
        return q;
    }

    /** Рядок виклику; для create_ticket з підтвердженням — окремо «підтвердження: … → y/N» і «результат: …». */
    private static void appendCall(StringBuilder sb, String prefix, int turn, Call c) {
        if (c.confirmation() == null) {
            sb.append(prefix).append(turn).append("] ").append(c.text()).append(" результат: ").append(c.summary()).append('\n');
            return;
        }
        sb.append(prefix).append(turn).append("] ").append(c.text()).append('\n');
        sb.append("        підтвердження: Підтвердити? [y/N] → ").append(c.confirmation()).append('\n');
        sb.append("        результат: ").append(c.summary()).append('\n');
    }

    /** Траса текстом, як у консолі chat (слайд 19). */
    public String render() {
        StringBuilder sb = new StringBuilder();
        for (Event e : events) {
            switch (e.kind()) {
                case "student" -> sb.append("> ").append(e.text()).append('\n');
                case "turn" -> {
                    for (Call c : e.calls()) appendCall(sb, "[хід ", e.turn(), c);
                    if (e.calls().isEmpty()) sb.append("[хід ").append(e.turn()).append(e.text().startsWith("роутер") || e.text().startsWith("відповідь:") ? "] " : "] агент: ").append(e.text().strip().replace("\n", " ")).append('\n');
                    sb.append("        токени вх/вих: ").append(e.inputTokens()).append(" / ").append(e.outputTokens())
                            .append(e.thinkingTokens() > 0 ? " (з них міркування " + e.thinkingTokens() + ")" : "")
                            .append(", затримка ").append(e.latencyMs()).append(" мс").append(e.cached() ? " (з кешу)" : "").append('\n');
                }
                case "code" -> {
                    for (Call c : e.calls()) appendCall(sb, "[крок коду ", e.turn(), c);
                }
                case "error" -> sb.append("[хід ").append(e.turn()).append("] ПОМИЛКА: ").append(e.text()).append('\n');
                case "handoff" -> sb.append("агент: ").append(e.text()).append('\n');
                default -> {
                }
            }
        }
        return sb.toString();
    }
}

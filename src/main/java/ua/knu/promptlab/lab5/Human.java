package ua.knu.promptlab.lab5;

import ua.knu.promptlab.ToolCall;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Locale;

/**
 * Лабораторна 5. Людина в циклі (слайд 14): перед кожним create_ticket код показує, що буде створено, і питає «Підтвердити? [y/N]».
 * Велика N — за замовчуванням «ні»: Enter без відповіді = відмова.
 */
public interface Human {

    /** true — людина ввела y; false — будь-що інше. */
    boolean approve(int turn, ToolCall call, String what);

    /** Що саме відповіла людина на останнє [y/N] — для траси («y», «N», «(Enter) = N»); null — не відомо (тоді «y» / «N» за результатом). */
    default String lastAnswer() {
        return null;
    }

    /** Відповідь для траси: «y», «N», «(Enter) = N» або «<текст> = N». */
    static String describe(String raw) {
        String a = raw == null ? "" : raw.strip();
        if (isYes(a)) return a.equals("y") ? "y" : a + " = y";
        if (a.isEmpty()) return "(Enter) = N";
        return a.equals("N") ? "N" : a + " = N";
    }

    /** Batch: людини немає — завжди «N» (агент має чесно повідомити студента, що звернення не створено). */
    static Human batch(PrintStream out) {
        return new Human() {
            public boolean approve(int turn, ToolCall call, String what) {
                if (out != null) out.println("[хід " + turn + "] create_ticket: " + what + ". Підтвердити? [y/N] → N (batch: людини немає)");
                return false;
            }

            public String lastAnswer() {
                return "N (batch: людини немає)";
            }
        };
    }

    /** Chat: питання в консоль, відповідь — з того самого потоку введення, що й повідомлення студента. */
    static Human console(BufferedReader in, PrintStream out, StringBuilder transcript) {
        return new Human() {
            private String last;

            public boolean approve(int turn, ToolCall call, String what) {
                String q = "[хід " + turn + "] create_ticket: " + what + ". Підтвердити? [y/N]";
                out.println(q);
                out.print("> ");
                out.flush();
                String line;
                try {
                    line = in.readLine();
                } catch (IOException e) {
                    line = null;
                }
                String a = line == null ? "" : line.strip();
                last = line == null ? "(кінець введення) = N" : describe(a);
                if (transcript != null) transcript.append(q).append("\n> ").append(a).append("\n");
                return isYes(a);
            }

            public String lastAnswer() {
                return last;
            }
        };
    }

    static boolean isYes(String a) {
        String s = a == null ? "" : a.strip().toLowerCase(Locale.ROOT);
        return s.equals("y") || s.equals("yes") || s.equals("т") || s.equals("так");
    }
}

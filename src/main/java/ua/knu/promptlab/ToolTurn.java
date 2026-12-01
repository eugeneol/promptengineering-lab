package ua.knu.promptlab;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * Лабораторна 5. Один хід агента — одна відповідь моделі з інструментами.
 *
 * @param response     текст, токени, затримка, сира відповідь (як у звичайного запиту)
 * @param modelMessage повідомлення моделі у форматі API, яке треба дописати в історію БЕЗ ЗМІН (слайд 9): Gemini — увесь
 *                     candidates[0].content з усіма parts, включно з thoughtSignature; Claude — {"role": "assistant", "content": […]}
 *                     з усіма блоками, включно з thinking
 * @param calls        виклики інструментів (порожньо — модель відповіла текстом: відповідь або питання до студента)
 */
public record ToolTurn(LlmResponse response, JsonNode modelMessage, List<ToolCall> calls) {

    public String text() {
        return response.text();
    }

    public boolean hasCalls() {
        return !calls.isEmpty();
    }
}

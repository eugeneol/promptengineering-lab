package ua.knu.promptlab;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Лабораторна 5. Один виклик інструмента, який попросила модель (слайд 5, етап 2): це лише текст — назва й аргументи.
 * Виконує його наш код.
 *
 * @param id   Claude — id блоку tool_use (на нього посилається tool_result); Gemini — functionCall.id, якщо API його повернув, інакше null
 * @param args аргументи (JSON-об'єкт; порожній, якщо параметрів немає)
 */
public record ToolCall(String id, String name, JsonNode args) {
}

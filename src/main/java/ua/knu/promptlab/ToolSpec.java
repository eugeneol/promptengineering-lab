package ua.knu.promptlab;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Лабораторна 5. Опис одного інструмента для моделі (слайд 5, етап 1): назва, опис (теж промпт — слайд 7) і параметри у вигляді
 * JSON-схеми, як у лабі 3. Клієнт сам перекладає його у формат свого API:
 * Gemini — {@code tools: [{functionDeclarations: [{name, description, parameters}]}]}, Claude — {@code tools: [{name, description, input_schema}]}.
 *
 * @param parameters JSON-схема об'єкта аргументів ({"type": "object", "properties": {…}, "required": […]}); без параметрів — порожні properties
 */
public record ToolSpec(String name, String description, JsonNode parameters) {

    /** Чи має інструмент хоч один параметр (Gemini для функції без параметрів поле parameters не надсилає). */
    public boolean hasParameters() {
        return parameters != null && parameters.path("properties").size() > 0;
    }
}

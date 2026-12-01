package kz.zacklayr.tlschat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Calls Gemini for messages explicitly marked with the !!! trigger. */
final class GeminiChatAssistant {
    private static final String API_KEY = System.getenv("GEMINI_API_KEY");
    private static final String MODEL = System.getenv().getOrDefault("GEMINI_MODEL", "gemini-2.5-flash");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private GeminiChatAssistant() {
    }

    static boolean enabled() {
        return API_KEY != null && !API_KEY.isBlank();
    }

    static boolean shouldTrigger(String chatId, String text) {
        return !"anonymous".equals(chatId) && text != null
                && (isAutomaticSupport(chatId) || text.contains("!!!"));
    }

    static boolean isAutomaticSupport(String chatId) {
        return "helpdesk".equals(chatId) || "executive-support".equals(chatId)
                || "dept-support".equals(chatId);
    }

    static final class ApiException extends IOException {
        final int status;
        ApiException(int status) {
            super("Gemini returned HTTP " + status);
            this.status = status;
        }
    }

    static String failureMessage(Exception error) {
        if (error instanceof ApiException api) {
            return switch (api.status) {
                case 400 -> "Gemini: запрос отклонён (HTTP 400). Проверьте ключ API, настройки запроса и доступность сервиса для проекта.";
                case 401, 403 -> "Gemini: доступ отклонён (HTTP " + api.status + "). Проверьте GEMINI_API_KEY и ограничения ключа в Google AI Studio.";
                case 404 -> "Gemini: модель не найдена (HTTP 404). Проверьте GEMINI_MODEL в Heroku.";
                case 429 -> "Gemini: превышен лимит запросов или квота (HTTP 429). Проверьте квоту проекта в Google AI Studio.";
                default -> "Gemini временно недоступен (HTTP " + api.status + "). Повторите запрос позже.";
            };
        }
        if (error instanceof IllegalStateException) {
            return "ИИ не настроен: добавьте GEMINI_API_KEY в Config Vars приложения Heroku.";
        }
        return "Не удалось получить ответ Gemini: ошибка соединения, тайм-аут или пустой ответ. Повторите запрос позже.";
    }

    static String answer(String chatId, String chatName, String question) throws IOException, InterruptedException {
        return answer(chatId, chatName, question, "", "");
    }

    static String answer(String chatId, String chatName, String question,
                         String conversation, String files) throws IOException, InterruptedException {
        if (!enabled()) {
            throw new IllegalStateException("GEMINI_API_KEY is not configured");
        }
        String instruction = profile(chatId, chatName);
        instruction += "\nОтвечай по-русски коротко и конкретно. Не используй корпоративные шаблоны, эмодзи, длинные заголовки и выдуманные решения. "
                + "Сначала дай прямой ответ, затем максимум 2 коротких пункта действий. Если это сводка — максимум 3 строки: факт, решение, следующий шаг. "
                + "Не пиши, что сотрудник должен что-то сделать, если это не следует из переписки.";
        String prompt = "Ты встроенный ИИ корпоративного чата '" + chatName + "'.\n"
                + instruction + "\n\nЗапрос сотрудника:\n" + question;
        if (!conversation.isBlank()) {
            prompt += "\n\nПоследние сообщения этого чата:\n" + conversation;
        }
        if (!files.isBlank()) {
            prompt += "\n\nВложения этого чата:\n" + files;
        }
        String body = "{\"systemInstruction\":{\"parts\":[{\"text\":\""
                + jsonEscape(instruction)
                + "\"}]},\"contents\":[{\"parts\":[{\"text\":\""
                + jsonEscape(prompt) + "\"}]}],\"generationConfig\":{\"temperature\":0.3}}";
        String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/"
                + MODEL + ":generateContent";
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(45))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", API_KEY.trim())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new ApiException(response.statusCode());
        }
        String text = jsonString(response.body(), "text");
        if (text == null || text.isBlank()) {
            throw new IOException("Gemini returned an empty response");
        }
        text = text.trim();
        return text.length() <= 4000 ? text : text.substring(0, 3900) + "\n[Ответ сокращён. Попросите продолжить.]";
    }

    private static String profile(String chatId, String chatName) {
        Map<String, String> profiles = Map.ofEntries(
                Map.entry("general", "Будь корпоративным координатором: кратко суммируй, выделяй решения и следующие шаги."),
                Map.entry("gamedev-all", "Помогай команде разработки игр: предлагай практичные решения и учитывай сроки, риски и зависимости."),
                Map.entry("dept-engine", "Работай как инженер движка: анализируй архитектуру, производительность, ошибки и предлагай проверяемые решения."),
                Map.entry("dept-integrations", "Помогай с интеграциями и портированием: сравнивай API, форматы данных, совместимость и план миграции."),
                Map.entry("dept-gamedesign", "Работай как геймдизайнер: помогай с механиками, балансом, UX и тестируемыми гипотезами."),
                Map.entry("dept-art", "Работай как арт-директор: формируй понятные брифы, референсные направления и критерии приёмки."),
                Map.entry("dept-narrative", "Работай как редактор нарратива: улучшай диалоги, персонажей, структуру сцен и непротиворечивость мира."),
                Map.entry("dept-audio", "Помогай аудиокоманде: формируй звуковые задачи, категории, требования к ассетам и план интеграции."),
                Map.entry("dept-localization", "Работай как редактор локализации: переводи естественно, сохраняй термины, тон и контекст игры."),
                Map.entry("dept-support", "Работай как технический triage-агент: классифицируй проблему, собирай диагностику и предлагай следующий шаг."),
                Map.entry("dept-security", "Работай как помощник по безопасности: оценивай риск, не проси секреты и предлагай безопасный план реагирования."),
                Map.entry("dept-qa", "Работай как QA-инженер: создавай тест-кейсы, чек-листы, сценарии воспроизведения и критерии готовности."),
                Map.entry("dept-projects", "Работай как PM: превращай обсуждение в задачи, владельцев, сроки, риски и краткий статус."),
                Map.entry("helpdesk", "Работай как первая линия поддержки: диагностируй проблему, классифицируй тикет и эскалируй опасные случаи."));
        return profiles.getOrDefault(chatId,
                "Отвечай как полезный ассистент этого чата. Учитывай его тему, не выдумывай факты и явно отмечай предположения.");
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }

    private static String jsonString(String json, String key) {
        String marker = "\"" + key + "\":";
        int start = json.indexOf(marker);
        if (start < 0) return null;
        start += marker.length();
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) start++;
        if (start >= json.length() || json.charAt(start) != '\"') return null;
        StringBuilder result = new StringBuilder();
        boolean escaped = false;
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                result.append(c == 'n' ? '\n' : c == 'r' ? '\r' : c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '\"') {
                return result.toString();
            } else {
                result.append(c);
            }
        }
        return null;
    }
}

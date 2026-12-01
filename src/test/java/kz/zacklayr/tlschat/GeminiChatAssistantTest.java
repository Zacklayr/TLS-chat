package kz.zacklayr.tlschat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GeminiChatAssistantTest {
    @Test
    void triggersInEveryChatExceptAnonymous() {
        for (String id : new String[]{"general", "almaty", "custom", "dm-example"}) {
            assertTrue(GeminiChatAssistant.shouldTrigger(id, "!!! привет"));
            assertTrue(GeminiChatAssistant.shouldTrigger(id, "!!!привет"));
            assertFalse(GeminiChatAssistant.shouldTrigger(id, "привет"));
        }
        assertTrue(GeminiChatAssistant.shouldTrigger("helpdesk", "привет"));
        assertTrue(GeminiChatAssistant.shouldTrigger("executive-support", "нужна помощь"));
        assertFalse(GeminiChatAssistant.shouldTrigger("anonymous", "!!! привет"));
        assertFalse(GeminiChatAssistant.shouldTrigger("general", null));
    }

    @Test
    void explainsApiFailuresWithoutExposingCredentials() {
        for (int status : new int[]{400, 401, 403, 404, 429, 503}) {
            assertTrue(GeminiChatAssistant.failureMessage(new GeminiChatAssistant.ApiException(status))
                    .contains("HTTP " + status));
        }
        assertTrue(GeminiChatAssistant.failureMessage(new IllegalStateException())
                .contains("GEMINI_API_KEY"));
    }
}

package com.tongji.llm.rag;

import com.tongji.llm.observe.ObservedModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;

/** Keep per-request settings off the shared client used by other product features. */
@Component
final class FocusedChat {
    private final ChatClient client;
    private final ChatClient balanced;

    FocusedChat(ChatClient fallback,
                @Value("${spring.ai.deepseek.base-url:https://api.deepseek.com}") String url,
                @Value("${spring.ai.deepseek.api-key:}") String key,
                @Value("${zhiguang.assistant.fast-focus:true}") boolean fast) {
        if (!fast || key.isBlank()) {
            client = balanced = fallback;
            return;
        }
        client = build(url, key, false);
        balanced = build(url, key, true);
    }

    private static ChatClient build(String url, String key, boolean lowReasoning) {
        var chat = DeepSeekChatModel.builder().deepSeekApi(OverviewModel.api(url, key, lowReasoning))
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
        return ObservedModel.client(chat, lowReasoning ? "low" : "quick");
    }

    // Preserve full reasoning for revisiting earlier decisions, explicit source checks
    // or reconciling conflicting claims. Keep direct, local questions inexpensive.
    static ChatClient route(ChatClient full, ChatClient low, ChatClient quick,
                            int priorTurns, boolean checkFacts, boolean complex) {
        if (priorTurns > 0 || checkFacts) return full;
        if (!complex && quick != null) return quick;
        return low != null ? low : full;
    }

    ChatClient balanced() {
        return balanced;
    }

    ChatClient client() {
        return client;
    }
}

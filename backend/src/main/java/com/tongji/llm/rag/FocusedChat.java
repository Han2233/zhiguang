package com.tongji.llm.rag;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;

/** Shared only by public mention and text-selection requests. */
@Component
final class FocusedChat {
    private final ChatClient client;

    FocusedChat(ChatClient fallback,
                @Value("${spring.ai.deepseek.base-url:https://api.deepseek.com}") String url,
                @Value("${spring.ai.deepseek.api-key:}") String key,
                @Value("${zhiguang.assistant.fast-focus:true}") boolean fast) {
        if (!fast || key.isBlank()) {
            client = fallback;
            return;
        }
        var chat = DeepSeekChatModel.builder().deepSeekApi(OverviewModel.api(url, key))
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
        client = ChatClient.builder(chat).build();
    }

    ChatClient client() {
        return client;
    }
}

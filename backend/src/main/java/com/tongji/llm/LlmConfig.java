package com.tongji.llm;

import com.tongji.llm.observe.ObservedModel;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LlmConfig {
    @Bean
    public ChatClient chatClient(@Qualifier("deepSeekChatModel") ChatModel chatModel) {
        return ObservedModel.client(chatModel, "default");
    }

    @Bean
    @ConditionalOnProperty(name = "zhiguang.ai.observation.enabled", matchIfMissing = true)
    public RestClientCustomizer aiAttemptCounter() {
        return builder -> builder.requestFactory(ObservedModel.attempts());
    }
}

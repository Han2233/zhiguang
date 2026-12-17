package com.tongji.llm.service.impl;

import com.tongji.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatOptions;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowPostDescriptionServiceImplTest {
    private final ChatClient chat = mock(ChatClient.class);
    private final ChatClient.ChatClientRequestSpec prompt = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
    private final ChatClient.CallResponseSpec reply = mock(ChatClient.CallResponseSpec.class);
    private final KnowPostDescriptionServiceImpl service = new KnowPostDescriptionServiceImpl(chat);

    @Test
    void usesFlashWithReasoningHeadroomAndCapsUserFacingLength() {
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.call()).thenReturn(reply);
        when(reply.content()).thenReturn("“" + "摘要🚲".repeat(30) + "”");
        String output = service.generateDescription("一段正文");
        assertEquals(50, output.codePointCount(0, output.length()));
        var options = ArgumentCaptor.forClass(DeepSeekChatOptions.class);
        verify(prompt).options(options.capture());
        assertEquals("deepseek-flash", options.getValue().getModel());
        assertEquals(1024, options.getValue().getMaxTokens());
    }

    @Test
    void rejectsBlankSourceWithoutCallingTheModel() {
        assertThrows(BusinessException.class, () -> service.generateDescription("  "));
        verifyNoInteractions(chat);
    }

    @Test
    void reportsEmptyOutputAndSanitizesProviderErrors() {
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.call()).thenReturn(reply);
        when(reply.content()).thenReturn("  ").thenThrow(new IllegalStateException("provider secret"));
        assertEquals("摘要生成失败，请稍后重试",
                assertThrows(BusinessException.class, () -> service.generateDescription("正文")).getMessage());
        assertEquals("摘要生成失败，请稍后重试",
                assertThrows(BusinessException.class, () -> service.generateDescription("正文")).getMessage());
    }
}

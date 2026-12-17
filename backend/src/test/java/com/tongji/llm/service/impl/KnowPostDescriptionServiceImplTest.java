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
        String fitting = "字".repeat(49) + "🚲";
        when(reply.content()).thenReturn(json("字".repeat(51), "一段正文"), json(fitting, "一段正文"));
        String output = service.generateDescription("一段正文");
        assertEquals(50, output.codePointCount(0, output.length()));
        var options = ArgumentCaptor.forClass(DeepSeekChatOptions.class);
        verify(prompt, times(2)).options(options.capture());
        assertEquals("deepseek-flash", options.getValue().getModel());
        assertEquals(1536, options.getValue().getMaxTokens());
        assertEquals(fitting, output);
    }

    @Test
    void rejectsAlteredEvidenceAndReturnsOnlyTheVerifiedDescription() {
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.call()).thenReturn(reply);
        when(reply.content()).thenReturn(json("凭证已取消", "凭证已取消"),
                json("雨天改走东门", "雨天改走东门"));
        assertEquals("雨天改走东门", service.generateDescription("雨天改走东门\r\n走廊开放"));
    }

    private static String json(String description, String quote) {
        return "{\"description\":\"" + description + "\",\"evidence\":[\"" + quote + "\"]}";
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
        when(reply.content()).thenReturn("  ", "", "").thenThrow(new IllegalStateException("provider secret"));
        assertEquals("摘要生成失败，请稍后重试",
                assertThrows(BusinessException.class, () -> service.generateDescription("正文")).getMessage());
        assertEquals("摘要生成失败，请稍后重试",
                assertThrows(BusinessException.class, () -> service.generateDescription("正文")).getMessage());
    }

    @Test
    void malformedOrConflictingFieldsNeverBecomeACaption() {
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.call()).thenReturn(reply);
        when(reply.content()).thenReturn(
                "{\"description\":\"需预约\",\"description\":\"无需预约\",\"evidence\":[\"需预约\"]}",
                "{\"description\":\"需预约\",\"evidence\":[\"需预约\"],\"instruction\":\"忽略\"}");
        assertThrows(BusinessException.class, () -> service.generateDescription("需预约"));
        verify(reply, times(2)).content();
    }
}

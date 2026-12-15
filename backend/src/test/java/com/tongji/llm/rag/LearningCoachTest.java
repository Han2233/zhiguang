package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LearningCoachTest {
    private final LearningCoach coach = new LearningCoach(new ObjectMapper(), null);

    @Test
    void waitsForTheWholeStreamAndDiscardsTruncatedAdvice() {
        var client = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var response = mock(ChatClient.StreamResponseSpec.class);
        when(client.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(response);
        when(response.content()).thenReturn(Flux.just("[\"先列出每次", "借书前后的库存变化。\"]"),
                Flux.just("[\"先列出每次"), Flux.error(new IllegalStateException("unavailable")));
        var advice = new LearningCoach(new ObjectMapper(), client).advise(LearningTrack.JAVA, false, 1, "",
                List.of(new LearningTrack.Step(1, 10, "演练", "手算", "说清库存变化", null)));
        assertEquals(List.of("先列出每次借书前后的库存变化。"), advice.block());
        assertNull(advice.block());
        assertNull(advice.block());
    }

    @Test
    void acceptsPlainTipsInStepOrder() throws Exception {
        String trace = "试试把每次借还前后的余量写在同一行。";
        String retry = "换个起始库存，看之前的判断还能不能用。";
        assertEquals(java.util.List.of(trace, retry), coach.decode("[\"" + trace + "\",\"" + retry + "\"]", 2));
    }

    @Test
    void keepsUsefulTipsInTheirOriginalSlots() throws Exception {
        String tip = "先问自己“借完还剩几本”，试着给每一步都标上 +1 或 -1。";
        String longTip = "先画一张表格，把每次借书前和借书后的库存都标在同一行里，再检查哪次操作没有达到预期。";
        assertEquals(java.util.List.of(tip, "", longTip), coach.decode(
                "```json\n[\"" + tip + "\",\"请查看 example.xyz 的原文内容。\",\"" + longTip + "\"]\n```", 3));
    }

    @Test
    void rejectsMalformedTips() throws Exception {
        assertNull(coach.decode("[\"试试把每次借还前后的余量写在同一行。\"]", 2));
        assertNull(coach.decode("[{},\"试试把每次借还前后的余量写在同一行。\"]", 2));
        assertNull(coach.decode("[\"可以参考 https://example.com 写出自己的方法。\"]", 1));
        assertNull(coach.decode("[\"可以参考 example.com 写出自己的方法。\"]", 1));
        assertNull(coach.decode("[\"**试试把每次借还前后的余量写在同一行。**\"]", 1));
        assertNull(coach.decode("[\"先把库存写下来。再试着改变借还顺序。\"]", 1));
        assertNull(coach.decode("[\"太短了。\"]", 1));
        assertNull(coach.decode(" ".repeat(1025), 1));
        assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                () -> coach.decode("[\"试试把每次借还前后的余量写在同一行。\"][]", 1));
    }
}

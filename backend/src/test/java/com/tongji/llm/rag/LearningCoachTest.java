package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LearningCoachTest {
    private final LearningCoach coach = new LearningCoach(new ObjectMapper(), null);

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

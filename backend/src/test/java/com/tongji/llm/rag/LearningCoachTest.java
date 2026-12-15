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
    void rejectsMalformedTipsAsAWhole() throws Exception {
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

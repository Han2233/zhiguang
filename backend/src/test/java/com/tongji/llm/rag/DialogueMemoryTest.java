package com.tongji.llm.rag;

import com.tongji.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DialogueMemoryTest {
    @Test
    void rejectsMisalignedOrOversizedHistoryAndSupportsLegacyQuestions() {
        List<String> q = List.of(" 带什么？ ");
        assertThrows(BusinessException.class, () -> new DialogueMemory(q, List.of()));
        assertThrows(BusinessException.class, () -> new DialogueMemory(q, List.of("一".repeat(1051))));
        assertThrows(BusinessException.class, () -> new DialogueMemory(Collections.nCopies(33, "问题"), null));
        assertThrows(BusinessException.class, () -> new DialogueMemory(List.of(" "), null));
        var request = new DialogueMemory(q, null).input("怎么带？", List.of());
        assertEquals(List.of("带什么？"), request.get("previousQuestions"));
        assertFalse(request.containsKey("previousAnswers"));
    }

    @Test
    void recoversOldChoicesAndCorrectionsWithoutMutatingTheNextWindow() {
        var first = new DialogueMemory(List.of("我想去海边"), null);
        var conversation = first.append("帮我列两种方案", "第一，坐船；第二，骑车。")
                .append("我就选第二个", "好").append("出发改成周二", "周二出发");
        for (int i = 0; i < 17; i++) conversation = conversation.append("沿途风景".repeat(50) + i, "景色" + i + "介绍".repeat(100));
        var view = conversation.relevant("按第二个安排，哪天出发？");
        assertEquals(8, view.questions().size());
        assertEquals(List.of("我想去海边", "帮我列两种方案", "我就选第二个", "出发改成周二"),
                view.questions().subList(0, 4));
        assertEquals("第一，坐船；第二，骑车。", view.answers().get(1));
        assertTrue(view.answers().getLast().startsWith("景色16"));
        assertEquals(21, conversation.questions().size());
        assertEquals(1, first.questions().size());
    }

    @Test
    void preservesTheDecisionAsWellAsTheListDespiteQuestionsAboutOtherActivities() {
        var memory = new DialogueMemory(List.of("参加社团"), null)
                .append("有哪些活动", "第一是游泳，第二是攀岩。")
                .append("我选第二个。", "好，攀岩。");
        for (int i = 0; i < 14; i++) memory = memory.append("游泳在哪里报名？", "活动中心".repeat(50));
        var view = memory.relevant("到哪里集合？");
        assertEquals("有哪些活动", view.questions().get(1));
        assertEquals("我选第二个。", view.questions().get(2));
        assertEquals("好，攀岩。", view.answers().get(2));
    }

    @Test
    void keepsEveryShortTurnWhenTheEntireConversationFitsEvenAtTheWindowLimit() {
        var memory = new DialogueMemory(List.of("办理手续"), List.of("先取号"));
        for (int i = 1; i < 32; i++) memory = memory.append("第" + i + "步", "到" + i + "号窗口");
        var view = memory.relevant("上次说的那步呢？");
        assertEquals(memory, view);
        assertEquals(memory.answers(), view.input("继续", List.of()).get("previousAnswers"));
        assertEquals(32, view.questions().size());
    }

    @Test
    void verboseAnswersAreTrimmedSeparatelyWithoutDroppingUserCorrections() {
        var memory = new DialogueMemory(List.of("去展览", "下午场，两个人。"), List.of("好", "已记下。"));
        for (int i = 0; i < 26; i++) memory = memory.append("展品" + i, "展品说明".repeat(200));
        var view = memory.relevant("我们什么时候去？");
        assertEquals(memory.questions(), view.questions());
        assertEquals(28, view.answers().size());
        assertEquals(8, view.answers().stream().filter(a -> !a.isEmpty()).count());
        var replies = (List<?>) view.input("上次的安排？", List.of()).get("previousAnswers");
        assertEquals("", replies.get(1));
        assertTrue(replies.stream().mapToInt(t -> t.toString().length()).sum() <= 2400);
        assertEquals(memory.answers().getLast(), replies.getLast());
    }

    @Test
    void capsAnswerExcerptsWithoutSplittingAnEmojiAndKeepsFirstAndLatest() {
        var memory = new DialogueMemory(List.of("首问"), List.of("😀".repeat(525)));
        for (int i = 1; i < 45; i++) memory = memory.append("问题" + i, "😀".repeat(600));
        assertEquals(32, memory.questions().size());
        assertEquals("首问", memory.questions().getFirst());
        assertEquals("问题14", memory.questions().get(1));
        var payload = memory.relevant("上次呢").input("上次呢", List.of());
        var replies = (List<?>)payload.get("previousAnswers");
        assertTrue(replies.stream().mapToInt(v -> v.toString().length()).sum() <= 2400);
        assertTrue(replies.stream().allMatch(v -> v.toString().codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff)));
        assertEquals("问题44", ((List<?>)payload.get("previousQuestions")).getLast());
    }

    @Test
    void retrievalDoesNotUseOldAnswersOrEarlierTopics() {
        var history = new DialogueMemory(List.of("查宿舍", "换个话题，去徒步", "想去山里"), List.of("旧答案", "旧答案", "旧答案"));
        var query = AssistantDialogue.retrievalQuery("怎么走？", history.questions());
        assertTrue(query.contains("徒步"));
        assertFalse(query.contains("宿舍") || query.contains("旧答案"));
        assertEquals("换个话题聊餐厅", AssistantDialogue.retrievalQuery("换个话题聊餐厅", history.questions()));
        assertTrue(AssistantDialogue.retrievalQuery("第二个", Collections.nCopies(8, "字".repeat(400))).length() <= 400);
    }
}

package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.common.exception.BusinessException;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReadingAnswerTest {
    private static final String BODY = "# 数据\r\n\r\n甲窗口等了 14 分钟。\r\n乙五次都赶得上。";
    private static final String SHA = ArticleBodyReader.sha256(BODY.getBytes(StandardCharsets.UTF_8));
    private static final String FIRST = "{\"block\":2,\"text\":\"建议乙\",\"quote\":\"乙五次都赶得上。\"}";
    private static final String SECOND = "{\"block\":2,\"text\":\"甲有风险\",\"quote\":\"甲窗口等了 14 分钟。\"}";
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final RagIndexService index = mock(RagIndexService.class);
    private final ChatClient chat = mock(ChatClient.class);
    private final ArticleBodyReader reader = mock(ArticleBodyReader.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final PrivateCommentSource comments = mock(PrivateCommentSource.class);
    private final RagQueryService service = new RagQueryService(vectors, chat, index, posts,
            new PublicFeedRevision(posts), reader, new ObjectMapper(), comments);
    private final KnowPostSource article = source("published", "public", 1);

    private KnowPostSource source(String status, String visible, long revision) {
        return new KnowPostSource(17L, 10L, status, visible, "排队", "url", SHA, "etag", revision);
    }

    private void allow() {
        when(posts.hasFeedVersionTable()).thenReturn(true);
        when(posts.findSourceById(17L, true)).thenReturn(article);
        when(reader.read("url", SHA)).thenReturn(BODY);
    }

    private ChatClient.ChatClientRequestSpec generate(Flux<String> deltas) {
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var response = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(response);
        when(response.content()).thenReturn(deltas);
        return request;
    }

    // A relevant passage may be split into several numbered snippets. Respond with
    // the actual id supplied to the model, and fail if retrieval missed the quote.
    private void answerFromPrompt(String quote, String answer) {
        var mapper = new ObjectMapper();
        var prompt = new java.util.concurrent.atomic.AtomicReference<String>();
        var request = generate(Flux.defer(() -> {
            try {
                for (var block : mapper.readTree(prompt.get()).path("passages")) {
                    if (block.path("content").asText().contains(quote)) {
                        return Flux.just(mapper.writeValueAsString(Map.of("block", block.get("block"),
                                "text", answer, "quote", quote)));
                    }
                }
                return Flux.error(new AssertionError("Missing evidence " + quote));
            } catch (java.io.IOException invalid) {
                return Flux.error(invalid);
            }
        }));
        when(request.user(anyString())).thenAnswer(call -> {
            prompt.set(call.getArgument(0));
            return request;
        });
    }

    private List<ReadingEvent> collect(String sha) {
        return service.answer(17, "该排哪边？", sha, 5, 1024).collectList().block(Duration.ofSeconds(5));
    }

    private List<String> types() {
        return collect(SHA).stream().map(ReadingEvent::type).toList();
    }

    @ParameterizedTest
    @CsvSource({"draft,public", "deleted,public", "published,private", "published,followers", "published,school"})
    void bothEndpointsRejectIneligibleSourcesEvenIfOldVectorsExist(String status, String visibility) {
        when(posts.findSourceById(17L, false)).thenReturn(source(status, visibility, 4));
        assertEquals(List.of("progress", "error"), types());
        assertTrue(service.streamAnswerFlux(17, "问题", 5, 512).single().block().contains("刷新"));
        verifyNoInteractions(chat, reader, index, vectors);
    }

    @Test
    void stalePageAndRevocationDuringDownloadPreventModelRequest() {
        allow();
        assertEquals("error", collect("0".repeat(64)).getLast().type());
        when(posts.findSourceById(17L, true)).thenReturn(article, source("deleted", "public", 2));
        assertEquals(List.of("progress", "error"), types());
        verifyNoInteractions(chat, index, vectors);
    }

    @Test
    void publishingSameBodyAgainDuringGenerationInvalidatesPreviousClaims() {
        allow();
        when(posts.findSourceById(17L, true)).thenReturn(article, article, article, source("published", "public", 3));
        generate(Flux.just(FIRST + "\n" + SECOND));
        var events = collect(SHA);
        assertEquals(List.of("progress", "claim", "error"), events.stream().map(ReadingEvent::type).toList());
        assertEquals("建议乙", events.get(1).text());
        assertTrue(events.getLast().text().contains("刷新"));
    }

    @Test
    void withdrawingAfterLastClaimCannotEndWithDone() {
        allow();
        when(posts.findSourceById(17L, true)).thenReturn(article, article, article, source("published", "private", 2));
        generate(Flux.just(FIRST));
        assertEquals(List.of("progress", "claim", "error"), types());
    }

    @Test
    void shortArticleReassemblesDeltasAndRejectsUnverifiableQuotesAndDuplicateClaims() {
        allow();
        generate(Flux.just("不可信内容\n" + FIRST.replace("2,", "1,") + "\n" + FIRST.replace("五次", "三次")
                + "\n" + FIRST.substring(0, 10), FIRST.substring(10) + "\r\n" + FIRST + "\n" + SECOND));
        var events = collect(SHA);
        assertEquals(List.of("progress", "claim", "claim", "done"), events.stream().map(ReadingEvent::type).toList());
        assertEquals(new ReadingEvent("claim", "建议乙", "乙五次都赶得上。", 4, 4), events.get(1));
        assertEquals(3, events.get(2).line());
        verifyNoInteractions(index, vectors);
    }

    @Test
    void numberedBlocksDisambiguateParagraphsButNotRepeatedTextInsideOneBlock() {
        var passage = new ReadingPassage(7, "同一句话\n同一句话\n**后文**");
        assertNull(passage.cite("重复", "同一句话"));
        assertEquals(new ReadingEvent("claim", "跨行", "同一句话\n**后文**", 8, 9),
                passage.cite("跨行", "同一句话\r\n**后文**"));
        assertNull(ReadingPassage.locate("重复段落\n\n重复段落", "重复段落"));
    }

    @Test
    void noVerifiedLongArticleMatchesMeansNoGeneration() {
        allow();
        String body = "填充".repeat(4300) + "\n\n真实句子";
        when(reader.read("url", SHA)).thenReturn(body);
        when(index.readyForReading(17L, SHA)).thenReturn(true);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("伪造句子", Map.of("postId", "17", "contentSha256", SHA,
                        "ragSchema", RagIndexService.SCHEMA)),
                new Document("真实句子", Map.of("postId", "17", "contentSha256", "old", "ragSchema", RagIndexService.SCHEMA)),
                new Document("真实句子", Map.of("postId", "18", "contentSha256", SHA, "ragSchema", RagIndexService.SCHEMA))));
        var events = collect(ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8)));
        assertEquals(List.of("progress", "insufficient", "done"), events.stream().map(ReadingEvent::type).toList());
        verifyNoInteractions(chat);
    }

    @Test
    void siteOverviewBudgetDoesNotChangeCallerLimitsOrShortAnswers() {
        allow();
        String longText = "展览门票请保留。".repeat(1600);
        when(reader.read("url", SHA)).thenReturn(longText, longText, BODY);
        var request = generate(Flux.just("{\"insufficient\":true}"));
        service.answerForReader(17, "概括全文", null, true, List.of(), null).collectList().block(Duration.ofSeconds(5));
        service.streamAnswerFlux(17, "概括全文", 5, 512).collectList().block(Duration.ofSeconds(5));
        service.answerForReader(17, "概括全文", null, true, List.of(), null).collectList().block(Duration.ofSeconds(5));
        var options = org.mockito.ArgumentCaptor.forClass(org.springframework.ai.deepseek.DeepSeekChatOptions.class);
        verify(request, times(3)).options(options.capture());
        assertEquals(List.of(4096, 512, 2048), options.getAllValues().stream().map(o -> o.getMaxTokens()).toList());
    }

    @Test
    void longReaderQuestionsLeaveSpaceForReasoningInBothPasses() {
        allow();
        when(reader.read("url", SHA)).thenReturn("自助柜需要现场取号。\n\n" + "其他材料。".repeat(2200));
        var request = generate(Flux.just("{\"text\":\"需要现场取号。\",\"ref\":1}"));
        var events = service.answerForReader(17, "自助柜需要怎么取号？", null, true, List.of(), null)
                .collectList().block(Duration.ofSeconds(5));
        assertTrue(events.stream().anyMatch(e -> "claim".equals(e.type())));
        var options = org.mockito.ArgumentCaptor.forClass(org.springframework.ai.deepseek.DeepSeekChatOptions.class);
        verify(request, times(2)).options(options.capture());
        assertEquals(List.of(3072, 3072), options.getAllValues().stream().map(o -> o.getMaxTokens()).toList());
    }

    @Test
    void longReviewCannotShowTheDraftAndOnlyReceivesItsValidatedExcerpts() throws Exception {
        allow();
        String quote = "先检查原始票据。";
        String body = quote + "\n\n" + "这段是其他内容。".repeat(1500);
        when(reader.read("url", SHA)).thenReturn(body);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(stream);
        when(stream.content()).thenReturn(
                Flux.just("{\"text\":\"周二要查票据\",\"block\":1,\"quote\":\"" + quote + "\"}"),
                Flux.just("{\"text\":\"先看原始票据\",\"ref\":1}"));
        var events = service.answerForReader(17, "概括全文", null, true, List.of(), null)
                .collectList().block(Duration.ofSeconds(5));
        assertFalse(events.toString().contains("周二"));
        assertTrue(events.contains(new ReadingEvent("claim", "先看原始票据", quote, 1, 1)));
        var sent = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request, times(2)).user(sent.capture());
        var review = new ObjectMapper().readTree(sent.getValue());
        assertEquals(1, review.get("passages").size());
        assertEquals(quote, review.at("/passages/0/content").textValue());
        assertFalse(sent.getValue().contains("其他内容"));
    }

    @Test
    void slowReadinessCannotHoldTheReaderOrBuildAnIndex() {
        allow();
        String quote = "自助柜需要现场取号。";
        String body = "其他材料。".repeat(2200) + "\n\n" + quote;
        when(reader.read("url", SHA)).thenReturn(body);
        when(index.readyForReading(17, SHA)).thenAnswer(call -> {
            Thread.sleep(8000);
            return false;
        });
        answerFromPrompt(quote, "先取号");
        var events = service.answer(17, "自助柜要取号吗？", null, 5, 1024)
                .collectList().block(Duration.ofSeconds(4));
        assertEquals(new ReadingEvent("claim", "先取号", quote, 3, 3), events.get(1));
        verify(index).readyForReading(17, SHA);
        verify(index, never()).ensureCurrentIndex(anyLong());
        verifyNoInteractions(vectors);
    }

    @Test
    void vectorFailureStillAnswersWithLateVerifiedEvidence() {
        allow();
        String quote = "占位符默认是半透明或浅灰色。";
        String body = "无关材料".repeat(10_000) + "\n\n" + quote;
        when(reader.read("url", SHA)).thenReturn(body);
        when(index.readyForReading(17L, SHA)).thenReturn(true);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException());
        answerFromPrompt(quote, "通常是浅灰色");
        var events = service.answer(17L, "占位符默认是什么颜色？",
                        ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8)), 5, 1024)
                .collectList().block(Duration.ofSeconds(5));
        assertEquals(new ReadingEvent("claim", "通常是浅灰色", quote, 3, 3), events.get(1));
    }

    @Test
    void longOverviewSamplesChaptersAndIncludesTheEnding() {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            body.append("## 第").append(i).append("章\n");
            body.append("这里是材料。".repeat(300)).append("\n\n");
        }
        body.append("这是全文最后一条例外。");
        var summary = ReadingRetrieval.summary(body.toString(), "总结整篇文章的要点");
        assertTrue(summary.partial());
        assertTrue(summary.passages().getFirst().text().startsWith("## 第1章"));
        assertTrue(summary.passages().getLast().text().endsWith("这是全文最后一条例外。"));
        assertTrue(summary.passages().stream().filter(p -> p.text().startsWith("##")).count() >= 4);
        assertTrue(summary.passages().stream().mapToInt(p -> p.text().length()).sum() <= 8000);
    }

    @Test
    void topicSummaryKeepsRelevantEvidenceBetweenChapterStarts() {
        var text = new StringBuilder();
        String refundRule = "退款条件：激活后仍可在七日内申请退款。";
        for (int i = 1; i <= 12; i++) {
            text.append("## 第").append(i).append("章\n\n");
            text.append("本段介绍展会布置及会场安排。".repeat(240)).append("\n\n");
            if (i == 7) text.append(refundRule).append("\n\n");
        }
        text.append("全文结束。");
        var generic = ReadingRetrieval.summary(text.toString(), "概括全文");
        assertTrue(generic.passages().stream().noneMatch(p -> p.text().contains(refundRule)));
        var focused = ReadingRetrieval.summary(text.toString(), "梳理文章中的退款条件");
        assertTrue(focused.partial());
        assertTrue(focused.passages().stream().anyMatch(p -> p.text().contains(refundRule)));
        assertTrue(focused.passages().stream().filter(p -> p.text().startsWith("##")).count() >= 4);
        assertTrue(focused.passages().getLast().text().endsWith("全文结束。"));
        assertTrue(focused.passages().stream().mapToInt(p -> p.text().length()).sum() <= 8000);
    }

    @Test
    void declineIsDifferentFromBadOutputAndProviderErrorsRemainPrivate() {
        allow();
        generate(Flux.just("{\"insufficient\":true}"));
        assertEquals(List.of("progress", "insufficient", "done"), types());
        generate(Flux.just(FIRST.replace("五次", "三次")));
        assertEquals(List.of("progress", "error"), types());
        generate(Flux.error(new RuntimeException("provider detail")));
        var error = collect(SHA).getLast();
        assertEquals("error", error.type());
        assertFalse(error.text().contains("provider detail"));
    }

    @Test
    void cancellingReleasesTheThreeRequestBudget() {
        allow();
        generate(Flux.never());
        var flux = service.answer(17, "问题", SHA, 5, 512);
        var a = flux.subscribe();
        var b = flux.subscribe();
        var c = flux.subscribe();
        try {
            assertEquals("error", flux.blockFirst().type());
            b.dispose();
            assertEquals("progress", flux.blockFirst().type());
        } finally {
            a.dispose();
            c.dispose();
        }
    }

    @Test
    void invalidParametersAndDisabledGenerationCostNothing() {
        assertThrows(BusinessException.class, () -> service.answer(17, " ", SHA, 5, 512));
        assertThrows(BusinessException.class, () -> service.streamAnswerFlux(17, null, 5, 512));
        assertThrows(BusinessException.class, () -> service.answer(17, "问".repeat(401), SHA, 5, 512));
        assertThrows(BusinessException.class, () -> service.answer(17, "问题", SHA, 9, 512));
        assertThrows(BusinessException.class, () -> service.answer(17, "问题", SHA, 5, 2049));
        ReflectionTestUtils.setField(service, "enabled", false);
        assertEquals(List.of("error"), types());
        verifyNoInteractions(posts, reader, index, vectors, chat);
    }

    @Test
    void modelDoesNotProvideTheQuoteUntilAfterTheBrowserReceivesText() {
        allow();
        var end = reactor.core.publisher.Sinks.<String>one();
        generate(Flux.just("{\"text\":\"先选乙").concatWith(end.asMono()));
        var events = service.answer(17, "问题", SHA, 5, 1024, true)
                .doOnNext(e -> {
                    if (e.type().equals("delta")) {
                        end.tryEmitValue("，更稳定\",\"block\":2,\"quote\":\"乙五次都赶得上。\"}\n");
                    }
                }).collectList().block(Duration.ofSeconds(4));
        assertEquals(List.of("progress","delta","claim","done"), events.stream().map(ReadingEvent::type).toList());
        assertEquals("先选乙", events.get(1).text());
        assertEquals("先选乙，更稳定", events.get(2).text());
    }

    @Test
    void shortFollowUpStreamsAnExplanationAndSendsOnlyThePreviousQuestions() throws Exception {
        allow();
        var end = reactor.core.publisher.Sinks.<String>one();
        var request = generate(Flux.just("{\"explanation\":\"取中间值")
                .concatWith(end.asMono()));
        var history = List.of("中位数怎么算？", "五个等待时间怎么排？");
        var events = service.answer(17, "为什么？", SHA, 5, 1024, true, history)
                .doOnNext(event -> {
                    if (event.type().equals("delta")) end.tryEmitValue("可以减小极端值的影响。\"}\n");
                }).collectList().block(Duration.ofSeconds(4));
        assertEquals("progress", events.getFirst().type());
        assertTrue(events.stream().anyMatch(event -> event.type().equals("delta")));
        assertEquals("done", events.getLast().type());
        var answer = events.get(events.size() - 2);
        assertEquals(new ReadingEvent("explanation", "取中间值可以减小极端值的影响。", null, null, null), answer);

        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        var json = new ObjectMapper();
        assertEquals(json.valueToTree(history), json.readTree(prompt.getValue()).get("previousQuestions"));
    }

    @Test
    void aPriorAnswerMayResolveAPronounButCannotValidateItsOwnQuote() throws Exception {
        allow();
        var request = generate(Flux.just("{\"block\":2,\"text\":\"免费\",\"quote\":\"本周全部免费\"}"));
        var events = service.answerForReader(17, "原文真的这么说吗？", SHA, true,
                        List.of("上一问"), null, List.of("本周全部免费"))
                .collectList().block(Duration.ofSeconds(4));
        assertFalse(events.stream().anyMatch(e -> e.type().equals("claim") || e.type().equals("explanation")));
        var payload = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request).user(payload.capture());
        var body = new ObjectMapper().readTree(payload.getValue());
        assertEquals("本周全部免费", body.get("previousAnswers").get(0).asText());
        assertFalse(body.path("passages").toString().contains("本周全部免费"));
    }

    @Test
    void uncitedExplanationsAreRejectedForExplicitSourceChecks() {
        allow();
        generate(Flux.just("{\"explanation\":\"作者说要选甲。\"}"));
        var events = service.answer(17, "原文说了什么？", SHA, 5, 1024, false, List.of())
                .collectList().block(Duration.ofSeconds(4));
        assertFalse(events.stream().anyMatch(event -> event.type().equals("explanation") || event.type().equals("claim")));
    }

    @Test
    void withdrawalBeforeExplanationBlocksTheFinalText() {
        allow();
        when(posts.findSourceById(17L, true)).thenReturn(article, article, source("published", "private", 2));
        generate(Flux.just("{\"explanation\":\"使用中位数可以减小极端值的影响。\"}"));
        var events = service.answer(17, "中位数是什么意思？", SHA, 5, 1024, false, List.of())
                .collectList().block(Duration.ofSeconds(4));
        assertEquals(List.of("progress", "error"), events.stream().map(ReadingEvent::type).toList());
    }

    @Test
    void sourceRevokedBeforeFirstFragmentBlocksEvenThePreview() {
        allow();
        when(posts.findSourceById(17L, true)).thenReturn(article, article, source("published", "private", 2));
        generate(Flux.just("{\"text\":\"不可见").concatWith(Flux.never()));
        var events = service.answer(17, "问题", SHA, 5, 1024, true).collectList().block(Duration.ofSeconds(4));
        assertEquals(List.of("progress", "error"), events.stream().map(ReadingEvent::type).toList());
        assertFalse(events.toString().contains("不可见"));
    }
    @Test
    void selectionUsesTheExactLineAndNearbyPassagesWithoutVectorSearch() throws Exception {
        allow();
        String body = "# 开始\n\n" + "长文".repeat(5_000)
                + "\n\n同一个句子。\n\n上一段提示。\n\n同一个句子。\n还有补充。";
        String hash = ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8));
        when(reader.read("url", SHA)).thenReturn(body);
        var request = generate(Flux.just("{\"text\":\"这段的原文。\",\"block\":1,\"quote\":\"同一个句子。\"}\n"));
        var events = service.answer(17, "这段是什么意思？", hash, 5, 1024, false, List.of(),
                new ReadingFocus.Selection("同一个句子。", 9, 9)).collectList().block(Duration.ofSeconds(5));
        assertEquals(List.of("progress", "claim", "done"), events.stream().map(ReadingEvent::type).toList());
        assertEquals(9, events.get(1).line());
        var argument = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request).user(argument.capture());
        var payload = new ObjectMapper().readTree(argument.getValue());
        assertEquals("同一个句子。", payload.path("selectedText").textValue());
        assertTrue(payload.path("passages").toString().contains("上一段提示。"));
        verifyNoInteractions(vectors, index, comments);
    }

    @Test
    void mismatchedOrAmbiguousSelectionFailsBeforeGeneration() {
        allow();
        var absent = service.answer(17, "解释一下", SHA, 5, 1024, false, List.of(),
                new ReadingFocus.Selection("乙五次都赶得上。", 3, 3)).collectList().block(Duration.ofSeconds(5));
        assertEquals("error", absent.getLast().type());
        assertTrue(absent.getLast().text().contains("划选"));
        assertTrue(new ReadingFocus.Selection("重复", 1, 1).passages("重复，重复").isEmpty());
        verifyNoInteractions(chat, vectors, comments);
    }

    @Test
    void privateQuestionUsesFreshHumanCommentAndDiscardsRemovedContext() throws Exception {
        allow();
        var material = new PrivateCommentSource.Text("为什么要先看队伍长度？", false);
        when(comments.read(17, 8)).thenReturn(material, material, null);
        var request = generate(Flux.just("{\"explanation\":\"可以估计还要等多久。\"}\n"));
        var events = service.answer(17, "为什么？", SHA, 5, 1024, false, List.of(),
                new ReadingFocus.Comment(8)).collectList().block(Duration.ofSeconds(5));
        assertEquals(List.of("progress", "error"), events.stream().map(ReadingEvent::type).toList());
        assertTrue(events.getLast().text().contains("评论"));
        var argument = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request).user(argument.capture());
        var payload = new ObjectMapper().readTree(argument.getValue());
        assertEquals(material.body(), payload.path("comment").path("body").textValue());
        assertFalse(payload.path("comment").path("isAuthor").booleanValue());
        assertFalse(payload.path("passages").toString().contains(material.body()));
    }

    @Test
    void focusContractRejectsMalformedFieldsAndKeepsLargeCommentIdsExact() throws Exception {
        var json = new ObjectMapper();
        assertEquals(new ReadingFocus.Comment(9_007_199_254_740_993L),
                ReadingFocus.parse(json.readTree("""
                        {"kind":"comment","id":"9007199254740993"}
                        """)));
        assertEquals(new ReadingFocus.Selection("第一行\n第二行", 7, 8),
                ReadingFocus.parse(json.readTree("""
                        {"kind":"selection","quote":"第一行\\n第二行","line":7,"endLine":8}
                        """)));
        for (var invalid : List.of(
                """
                {"kind":"comment","id":901}
                """, """
                {"kind":"comment","id":"9223372036854775808"}
                """, """
                {"kind":"comment","id":"9","body":"客户端伪造"}
                """, """
                {"kind":"selection","quote":"单行","line":7,"endLine":8}
                """)) {
            assertThrows(BusinessException.class, () -> ReadingFocus.parse(json.readTree(invalid)));
        }
    }


    @Test
    void anchoredSelectionKeepsTheExactLocationLongLineAndDistantQualification() {
        String quote = "暂时只开放南馆";
        String line = "树".repeat(1_500) + "入口有维修，" + quote + "。".repeat(1_500);
        String body = line + "\n\n" + "无关见闻。\n\n".repeat(500)
                + "北馆下周一仅复查，不保证恢复。";
        var selection = new ReadingFocus.Selection(quote, 1, 1);
        var selected = selection.passages(body, "北馆下周一能恢复吗？");
        assertEquals(new ReadingPassage(1, quote), selected.getFirst());
        assertTrue(selected.stream().anyMatch(p -> p.text().contains("入口有维修")));
        assertTrue(selected.stream().anyMatch(p -> p.line() > 1 && p.text().contains("仅复查")));
        assertTrue(selected.size() <= 8);
        assertTrue(selected.stream().mapToInt(p -> p.text().length()).sum() <= 6_000);
        assertTrue(new ReadingFocus.Selection(quote, 2, 2).passages(body, "复查").isEmpty());
    }

    @Test
    void privateFocusRejectsAChangedAncestorEvenWhenTargetIsUnchanged() throws Exception {
        allow();
        var old = new PrivateCommentSource.Text("照这个做", false,
                List.of(new com.tongji.comment.ReplyTrail.Turn("author", "雨天改走南门")));
        var changed = new PrivateCommentSource.Text(old.body(), false);
        when(comments.read(17, 8)).thenReturn(old, old, changed);
        var request = generate(Flux.just("{\"explanation\":\"避免淋雨。\"}\n"));
        var events = service.answer(17, "为什么？", SHA, 5, 1024, false, List.of(),
                new ReadingFocus.Comment(8)).collectList().block(Duration.ofSeconds(5));
        assertTrue(events.stream().noneMatch(e -> "explanation".equals(e.type())));
        assertTrue(events.stream().anyMatch(e -> "error".equals(e.type())));
        var input = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(request).user(input.capture());
        var payload = new ObjectMapper().readTree(input.getValue());
        assertEquals("雨天改走南门", payload.at("/comment/ancestors/0/body").asText());
        assertFalse(payload.path("passages").toString().contains("雨天改走南门"));
    }

    @Test
    void factualQuestionsKeepNormalRetrievalEvenWhenTheyAskAboutBenefits() {
        assertTrue(ReadingFocus.Selection.asksForExplanation("能打个比方吗？"));
        assertFalse(ReadingFocus.Selection.asksForExplanation("原文提到什么好处？"));
        assertFalse(ReadingFocus.Selection.asksForExplanation("按什么顺序操作，什么时候才能归还？"));
    }

    private static final String SUMMARY = "这篇文章的要点是什么？";

    private List<ReadingEvent> digest(long owner, String sha) {
        return service.answerForReader(17, SUMMARY, sha, true, List.of(), null)
                .contextWrite(c -> c.put(RagQueryService.READER_OWNER, owner))
                .collectList().block(Duration.ofSeconds(5));
    }

    @Test
    void publicDigestRechecksBodyAndVisibilityForEveryReader() {
        allow();
        generate(Flux.just(FIRST));
        var first = digest(1, SHA);
        var hit = digest(2, SHA);
        assertTrue(first.stream().anyMatch(e -> e.type().equals("claim")));
        assertEquals(List.of("progress", "claim", "done"), hit.stream().map(ReadingEvent::type).toList());
        verify(reader, times(2)).read("url", SHA);
        assertEquals("error", digest(3, "0".repeat(64)).getLast().type());
        when(posts.findSourceById(17L, true)).thenReturn(article, source("published", "private", 2));
        assertEquals(List.of("progress", "error"), digest(4, SHA).stream().map(ReadingEvent::type).toList());
        verify(chat, times(1)).prompt();
        when(posts.findSourceById(17L, true)).thenReturn(source("published", "public", 3));
        assertEquals("done", digest(5, SHA).getLast().type());
        verify(chat, times(2)).prompt();
    }

    @Test
    void recoverableVerificationReconnectsOnceAndNeverTrustsAnOldPublicDecision() {
        allow();
        generate(Flux.just(FIRST));
        var disconnected = new org.springframework.dao.RecoverableDataAccessException("disconnected");
        when(posts.findSourceById(17L, true)).thenReturn(article, article).thenThrow(disconnected).thenReturn(article);
        assertEquals("done", digest(1, SHA).getLast().type());
        when(posts.findSourceById(17L, true)).thenReturn(article).thenThrow(disconnected)
                .thenReturn(source("published", "private", 2));
        assertEquals(List.of("progress", "error"), digest(2, SHA).stream().map(ReadingEvent::type).toList());
        when(posts.findSourceById(17L, true)).thenReturn(article).thenThrow(disconnected, disconnected).thenReturn(article);
        assertEquals(List.of("progress", "error"), digest(3, SHA).stream().map(ReadingEvent::type).toList());
        verify(chat, times(1)).prompt();
    }

    @Test
    void genericRequestsHistoryAndPrivateFocusNeverConsumeOrPopulateAPublicDigest() {
        allow();
        generate(Flux.just(FIRST));
        when(comments.read(17, 8)).thenReturn(new PrivateCommentSource.Text("只在这里解释", false));
        for (int i = 0; i < 2; i++) {
            service.answerForReader(17, SUMMARY, SHA, false, List.of("个人信息"), null, List.of("历史回答")).blockLast();
            service.answerForReader(17, SUMMARY, SHA, false, List.of(), new ReadingFocus.Comment(8)).blockLast();
            service.answerForReader(17, SUMMARY, SHA, false, List.of(),
                    new ReadingFocus.Selection("甲窗口等了 14 分钟。", 3, 3)).blockLast();
            service.answerForReader(17, "请概括一下", SHA, false, List.of(), null).blockLast();
            service.answer(17, SUMMARY, SHA, 8, 2048).blockLast();
            digest(10, null);
            assertEquals("done", digest(11, SHA).getLast().type());
        }
        verify(chat, times(13)).prompt();
        ReflectionTestUtils.setField(service, "cacheEnabled", false);
        digest(12, SHA);
        digest(13, SHA);
        verify(chat, times(15)).prompt();
    }
}

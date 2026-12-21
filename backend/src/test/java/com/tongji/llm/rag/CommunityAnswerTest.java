package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.*;
import com.tongji.llm.rag.CommunityLibrary.Article;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommunityAnswerTest {
    private static final long A = 390160067753807872L;
    private static final long B = A + 1;
    private static final String SHA = "a".repeat(64);
    private static final String FIRST = """
            {"text":"两次等待不同","citations":[{"block":1,"quote":"甲等了14分钟"},{"block":2,"quote":"换锅那次是18分钟"}]}
            """;
    private static final String SECOND = """
            {"text":"没有证据表明原因相同","citations":[{"block":1,"quote":"原因不详。"}]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final CommunityLibrary library = mock(CommunityLibrary.class);
    private final ChatClient chat = mock(ChatClient.class);
    private final CommunityWriter writer = new CommunityWriter(json, chat);
    private final CommunityAssistant service = new CommunityAssistant(library, writer);
    private final List<Long> ids = List.of(A, B);
    private final Article a = article(A, "窗口比较", "甲等了14分钟，原因不详。");
    private final Article b = article(B, "排队记录", "换锅那次是18分钟。");
    private final List<CommunitySource> rows = List.of(a.row(), b.row());

    private static Article article(long id, String name, String text) {
        return new Article(new CommunitySource(id, 7L, name, "同学", "", null, "unused", SHA, null, 2), SHA, text);
    }

    private ChatClient.ChatClientRequestSpec setup(Flux<String> tokens) {
        when(library.current(ids)).thenReturn(rows);
        when(library.read(rows)).thenReturn(Mono.just(List.of(a, b)));
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var response = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(response);
        when(response.content()).thenReturn(tokens);
        return request;
    }

    private List<CommunityAnswer> run(long user, String question, List<Long> selection, String prior) {
        return service.answer(user, question, selection, prior).collectList().block(Duration.ofSeconds(5));
    }

    @Test
    void emitsSourcesBeforeMultiArticleClaimsAndPreservesExactIdsAndQuotes() throws Exception {
        setup(Flux.just("bad\n" + FIRST.substring(0, 13), FIRST.substring(13), FIRST, SECOND.strip()));
        var events = run(9, "原因一样吗", ids, null);
        assertEquals(List.of("progress","progress","sources","claim","claim","done"),
                events.stream().map(CommunityAnswer::type).toList());
        var sources = (Sources) events.get(2);
        assertEquals(ids.stream().map(String::valueOf).toList(), sources.sources().stream().map(Source::postId).toList());
        var claim = (Claim) events.get(3);
        assertEquals(List.of("甲等了14分钟","换锅那次是18分钟"), claim.citations().stream().map(Source::quote).toList());
        assertEquals(String.valueOf(B), claim.citations().getLast().postId());
        assertTrue(json.readTree(json.writeValueAsBytes(claim)).path("citations").get(0).get("postId").isTextual());
        assertFalse(json.writeValueAsString(sources).contains("unused"));
        verify(library, never()).discover(anyString());
    }

    @Test
    void oneWrongCitationDropsTheWholeConclusion() {
        var evidence = CommunityEvidence.select(List.of(a, b), "原因");
        var stream = Flux.just(FIRST.replace("18分钟", "17分钟"), FIRST.replace("block\":2", "block\":3"),
                FIRST.replace("block\":2", "block\":1"), FIRST.replace("block\":2", "block\":\"2\""), SECOND);
        List<CommunityAnswer> answers = writer.decode(stream, evidence).collectList().block();
        assertEquals(1, answers.size());
        assertEquals("没有证据表明原因相同", ((Claim) answers.getFirst()).text());
    }

    @Test
    void fiveLongDocumentsGetAnEvidenceBudgetAndExactLineNumbersBeyondFourThousand() {
        var documents = java.util.stream.LongStream.range(1,6).mapToObj(i ->
                article(i, "记录"+i, "普通段落".repeat(1210)+"\n\n换锅发生在最后一段。")).toList();
        var evidence = CommunityEvidence.select(documents, "换锅");
        assertEquals(5, evidence.previews().size());
        assertTrue(evidence.previews().stream().allMatch(s -> s.line() == 3 && s.quote().contains("换锅")));
        assertTrue(evidence.blocks().stream().mapToInt(b -> b.passage().text().length()).sum() <= 8000);
        assertEquals(5, evidence.blocks().stream().map(block -> block.article().row().id()).distinct().count());
    }

    @Test
    void followUpIsBoundToOwnerAndOriginalScopeAndInvalidatesOnWithdrawal() throws Exception {
        var request = setup(Flux.just(SECOND));
        var first = run(1, "平时甲更快吗", ids, null);
        String id = ((Done) first.getLast()).contextId();
        assertFalse(service.valid(2, id));
        assertEquals("CONTEXT_EXPIRED", ((Failure) run(2, "为什么", null, id).getLast()).code());
        assertTrue(service.valid(1, id));
        assertInstanceOf(Done.class, run(1, "那次原因呢", null, id).getLast());
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(request, times(2)).user(prompts.capture());
        var next = json.readTree(prompts.getValue());
        assertEquals("平时甲更快吗", next.get("previousQuestions").get(0).textValue());
        assertEquals("那次原因呢", next.get("question").textValue());
        assertEquals(List.of("没有证据表明原因相同"), json.convertValue(next.get("previousAnswers"), List.class));
        verify(library, times(2)).read(rows);
        verify(library, never()).discover(anyString());
        doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        assertFalse(service.valid(1, id));
        assertEquals("CONTEXT_EXPIRED", ((Failure) run(1, "那次原因呢", null, id).getLast()).code());
        verify(chat, times(2)).prompt();
    }

    @Test
    void onlyCompletedExplanationsEnterTheNextSearchAndRestoredAnswersNeverBecomeSources() throws Exception {
        var request = setup(Flux.just("{\"explanation\":\"比如先排甲，再排乙。\"}"));
        var initial = run(1, "举例", ids, null);
        var followUp = run(1, "第二个为什么？", null, ((Done) initial.getLast()).contextId());
        assertInstanceOf(Done.class, followUp.getLast());
        var sources = rows.stream().map(row ->
                new CommunityAssistant.SavedSource(row.id(), row.version(), SHA)).toList();
        var restored = service.restore(1, sources, List.of("换个例子"), List.of("不可信的说法")).block();
        assertFalse(service.valid(2, restored));
        run(1, "第二个为什么？", null, restored);
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(request, times(3)).user(prompts.capture());
        var first = json.readTree(prompts.getAllValues().get(0));
        assertFalse(first.has("previousAnswers"));
        assertEquals("比如先排甲，再排乙。", json.readTree(prompts.getAllValues().get(1)).path("previousAnswers").get(0).asText());
        var last = json.readTree(prompts.getValue());
        assertEquals("不可信的说法", last.path("previousAnswers").get(0).asText());
        assertFalse(last.path("passages").toString().contains("不可信的说法"));
    }

    @Test
    void savedScopeCreatesAnOwnerBoundContextWithoutAnyPreviousServerSession() throws Exception {
        var request = setup(Flux.just(SECOND));
        var versions = rows.stream().map(row ->
                new CommunityAssistant.SavedSource(row.id(), row.version(), SHA)).toList();
        var questions = List.of("最初的问题", "较早的问题", "上一问", "最后一问");
        String id = service.restore(37, versions, questions).block(Duration.ofSeconds(4));
        assertNotNull(id);
        verifyNoInteractions(chat);
        assertFalse(service.valid(3, id));
        assertEquals("CONTEXT_EXPIRED", ((Failure) run(3, "跟进", null, id).getLast()).code());
        assertTrue(service.valid(37, id));
        assertInstanceOf(Done.class, run(37, "跟进", null, id).getLast());
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        assertEquals(json.valueToTree(questions),
                json.readTree(prompt.getValue()).get("previousQuestions"));
        verify(library, never()).discover(anyString());
    }

    @Test
    void savedScopeCannotSurviveAWrongVersionWrongHashOrWithdrawalOfAnUncitedArticle() {
        setup(Flux.just(SECOND));
        var savedA = new CommunityAssistant.SavedSource(A, a.row().version(), SHA);
        var savedB = new CommunityAssistant.SavedSource(B, b.row().version(), SHA);
        var wrongVersion = new CommunityAssistant.SavedSource(B, "e".repeat(64), SHA);
        var wrongHash = new CommunityAssistant.SavedSource(B, b.row().version(), "e".repeat(64));
        var questions = List.of("原因");
        assertNull(service.restore(1, List.of(savedA, wrongVersion), questions).block(Duration.ofSeconds(4)));
        verify(library, never()).read(rows);
        assertNull(service.restore(1, List.of(savedA, wrongHash), questions).block(Duration.ofSeconds(4)));
        verify(library).read(rows);
        doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        assertNull(service.restore(1, List.of(savedA, savedB), questions).block(Duration.ofSeconds(4)));
        when(library.current(ids)).thenThrow(new CommunityLibrary.SourceChanged());
        assertNull(service.restore(1, List.of(savedA, savedB), questions).block(Duration.ofSeconds(4)));
        verify(library, times(2)).read(rows);
        verifyNoInteractions(chat);
    }

    @Test
    void aPendingRestoreSharesTheAssistantLimitAndCancellationReleasesItsSlot() {
        setup(Flux.just(SECOND));
        when(library.read(rows)).thenReturn(Mono.never());
        var saved = rows.stream().map(row ->
                new CommunityAssistant.SavedSource(row.id(), row.version(), SHA)).toList();
        var pending = service.restore(1, saved, List.of("问题")).subscribe();
        try {
            assertThrows(CommunityAssistant.Busy.class,
                    () -> service.restore(1, saved, List.of("问题")).block(Duration.ofSeconds(4)));
            assertEquals("BUSY", ((Failure) run(1, "问题", ids, null).getLast()).code());
        } finally {
            pending.dispose();
        }
        when(library.read(rows)).thenReturn(Mono.just(List.of(a, b)));
        assertNotNull(service.restore(1, saved, List.of("问题")).block(Duration.ofSeconds(4)));
    }

    @Test
    void evenAnUncitedDocumentCanRevokeAllClaimsBeforeDone() {
        setup(Flux.just(SECOND));
        doNothing().doNothing().doNothing().doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        var response = run(1, "原因", ids, null);
        assertEquals(List.of("progress","progress","sources","claim","error"),
                response.stream().map(CommunityAnswer::type).toList());
        assertEquals("SOURCE_CHANGED", ((Failure) response.getLast()).code());
    }

    @Test
    void aChangeBetweenPreviewAndPromptBlocksTheProviderCall() {
        setup(Flux.just(FIRST));
        doNothing().doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        var response = run(1, "原因", ids, null);
        assertEquals("SOURCE_CHANGED", ((Failure) response.getLast()).code());
        verify(chat, never()).prompt();
    }

    @Test
    void strictSelectionNeverFallsBackAndEmptyDiscoveryDoesNotInvokeAI() {
        when(library.current(ids)).thenThrow(new CommunityLibrary.SourceChanged());
        assertEquals("SOURCE_CHANGED", ((Failure) run(1, "问题", ids, null).getLast()).code());
        verify(library, never()).discover(anyString());
        when(library.discover("空")).thenReturn(Mono.just(new CommunityLibrary.Selection(List.of(), false)));
        var empty = run(1, "空", null, null);
        assertEquals(List.of("progress","insufficient","done"), empty.stream().map(CommunityAnswer::type).toList());
        assertNull(((Done) empty.getLast()).contextId());
        verifyNoInteractions(chat);
    }

    @Test
    void missingSearchResultsCanStartAndRestoreAnOwnerBoundGeneralConversation() throws Exception {
        String firstQuestion = "幂等是什么意思？";
        String explanation = "重复执行同一个操作时，只产生与执行一次相同的效果。";
        var request = setup(Flux.just(json.writeValueAsString(java.util.Map.of("explanation", explanation))));
        when(library.discover(firstQuestion)).thenReturn(Mono.just(new CommunityLibrary.Selection(List.of(), false)));

        var first = run(1, firstQuestion, null, null);
        assertEquals(List.of(), first.stream().filter(Sources.class::isInstance)
                .map(Sources.class::cast).findFirst().orElseThrow().sources());
        assertTrue(first.contains(new Notice("explanation", explanation)));
        String id = assertInstanceOf(Done.class, first.getLast()).contextId();
        assertNotNull(id);
        assertTrue(service.valid(1, id));
        assertFalse(service.valid(2, id));
        assertEquals("CONTEXT_EXPIRED", ((Failure) run(2, "为什么？", null, id).getLast()).code());
        assertTrue(run(1, "能举个例子吗？", null, id).contains(new Notice("explanation", explanation)));

        String restored = service.restore(1, List.of(), List.of(firstQuestion)).block(Duration.ofSeconds(4));
        assertNotNull(restored);
        assertTrue(service.valid(1, restored));
        assertFalse(service.valid(2, restored));
        assertTrue(run(1, "能举个例子吗？", null, restored).contains(new Notice("explanation", explanation)));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(request, times(3)).user(prompts.capture());
        assertEquals(firstQuestion, json.readTree(prompts.getValue()).path("previousQuestions").get(0).textValue());
        verify(library).discover(firstQuestion);
        verify(library, never()).discover("能举个例子吗？");
        verify(library, never()).read(anyList());
        verify(library, never()).verify(anyList());
    }

    @Test
    void failedModelDoesNotCommitHistoryAndOptOutStillReturnsPreviews() {
        setup(Flux.error(new IllegalStateException("private error")));
        for (boolean enabled : List.of(true, false)) {
            ReflectionTestUtils.setField(service, "generation", enabled);
            var events = run(1, "问题", ids, null);
            assertEquals(enabled ? List.of("progress","progress","sources","error")
                            : List.of("progress","progress","sources","insufficient","done"),
                    events.stream().map(CommunityAnswer::type).toList());
            if (enabled) assertEquals("UNAVAILABLE", ((Failure) events.getLast()).code());
            assertFalse(events.toString().contains("private error"));
        }
        verify(chat, times(1)).prompt();
    }

    @Test
    void anImmediateNextQuestionCanStartFromTheCompletionCallback() {
        setup(Flux.just("{\"insufficient\":true}"));
        var results = service.answer(1, "问题", ids, null)
                .concatWith(Flux.defer(() -> service.answer(1, "再问一次", ids, null)))
                .collectList().block(Duration.ofSeconds(5));
        assertEquals(2, results.stream().filter(Done.class::isInstance).count(), results::toString);
    }

    @Test
    void malformedAndTruncatedResponsesDoNotCommitHistoryButARealAbstentionCan() {
        for (Flux<String> tokens : List.of(Flux.<String>empty(), Flux.just("{invalid"))) {
            setup(tokens);
            var events = run(1, "问题", ids, null);
            assertEquals("UNAVAILABLE", assertInstanceOf(Failure.class, events.getLast()).code());
            assertTrue(events.stream().noneMatch(Done.class::isInstance));
        }
        setup(Flux.just("{\"insufficient\":true}"));
        assertEquals(List.of("progress","progress","sources","insufficient","done"),
                run(1, "问题", ids, null).stream().map(CommunityAnswer::type).toList());
    }

    @Test
    void failedStreamAfterFirstClaimWithdrawsTheTurn() {
        // Trigger the failure after the asynchronous database check, once the first claim is visible.
        Sinks.Empty<Void> disconnected = Sinks.empty();
        setup(Flux.just(FIRST).concatWith(disconnected.asMono().thenMany(Flux.empty())));
        var events = service.answer(1, "原因", ids, null).doOnNext(event -> {
            if (event instanceof Claim) disconnected.tryEmitError(new IllegalStateException("provider interrupted"));
        }).collectList().block(Duration.ofSeconds(5));
        assertEquals(List.of("progress","progress","sources","claim","error"),
                events.stream().map(CommunityAnswer::type).toList());
    }

    @Test
    void cancelledRequestsReleaseBothPerAccountAndGlobalSlots() {
        setup(Flux.never());
        var first = service.answer(1, "问题", ids, null).subscribe();
        var second = service.answer(2, "问题", ids, null).subscribe();
        try {
            assertEquals("BUSY", ((Failure) run(1, "问题", ids, null).getLast()).code());
            assertEquals("BUSY", ((Failure) run(3, "问题", ids, null).getLast()).code());
            first.dispose();
            assertEquals("progress", service.answer(1, "问题", ids, null).blockFirst().type());
        } finally {
            first.dispose();
            second.dispose();
        }
    }

    @Test
    void checksAllArticlesOnEveryVisibleFragmentAndNeverCreatesARevokedContext() {
        var next = Sinks.<String>one();
        setup(Flux.just("{\"text\":\"只能看到这部分").concatWith(next.asMono()));
        var response = service.answer(1, "问题", ids, null, true).doOnNext(event -> {
            if (event.type().equals("delta")) {
                doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
                next.tryEmitValue("不应再看到");
            }
        }).collectList().block(Duration.ofSeconds(4));
        assertEquals(List.of("progress","progress","sources","delta","error"),
                response.stream().map(CommunityAnswer::type).toList());
        assertEquals("只能看到这部分", ((Notice) response.get(3)).text());
        assertEquals("SOURCE_CHANGED", ((Failure) response.getLast()).code());
    }

    @Test
    void brokenMultiSourceQuoteRetractsOnlyItsPreviewAndValidConclusionStillWorks() {
        var evidence = CommunityEvidence.select(List.of(a, b), "原因");
        var stream = Flux.just("{\"text\":\"错的", "\",\"citations\":[{\"block\":1,\"quote\":\"没有这句话\"}]}\n",
                SECOND.substring(0, 12), SECOND.substring(12));
        var events = writer.decode(stream, evidence, true).collectList().block();
        assertEquals(List.of("delta", "discard", "delta", "claim"), events.stream().map(CommunityAnswer::type).toList());
        assertEquals("没有证据表明原因相同", ((Claim) events.getLast()).text());
    }
}

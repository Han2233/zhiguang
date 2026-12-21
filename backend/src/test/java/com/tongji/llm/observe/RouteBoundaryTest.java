package com.tongji.llm.observe;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.llm.rag.ArticleBodyReader;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.llm.rag.RagQueryService;
import com.tongji.llm.rag.ReadingFocus;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Observe the actual model adapter on each request. Output quality is checked separately with real models. */
class RouteBoundaryTest {
    private static final String BODY = "到柜台取号。屏幕叫到号码后再领取材料。";
    private static final String PRESET = "这篇文章的要点是什么？";
    private static final String LONG = "请概括这篇文章的核心内容，保留重要条件和结尾的补充。";

    @Test void verifiesPublicPresetsAndPrivateBoundaries() throws Exception {
        var selection = new ReadingFocus.Selection(BODY, 1, 1);
        var comment = new ReadingFocus.Comment(22);
        route(PRESET, 400, true, false, null, true, "quick");
        route(PRESET, 8000, true, false, null, true, "quick");
        route(LONG, 8001, true, false, null, true, "quick", "low");
        route(LONG, 8001, true, false, null, false, "default", "default");
        route(PRESET, 400, false, false, null, true, "default");
        route("作者建议先做什么？", 400, true, false, null, true, "default");
        route("然后做什么？", 400, true, true, null, true, "default");
        route("怎么理解？", 400, true, false, selection, true, "quick");
        route("这一步有什么注意事项？", 400, true, false, selection, true, "low");
        route("为什么？", 400, true, false, comment, true, "default");
    }

    private void route(String question, int length, boolean signed, boolean prior, ReadingFocus focus,
                       boolean routing, String... expected) throws Exception {
        var article = (BODY + "\n\n" + "以下是场馆内的取号说明，材料须在叫号后领取。\n\n".repeat(420)).substring(0, length - 1) + "。";
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(article.getBytes(StandardCharsets.UTF_8)));
        var posts = mock(KnowPostMapper.class);
        when(posts.hasFeedVersionTable()).thenReturn(true);
        when(posts.findSourceById(eq(1L), anyBoolean())).thenReturn(
                new KnowPostSource(1L, 2L, "published", "public", "取号", "article", sha, "etag", 1L));
        var reader = mock(ArticleBodyReader.class);
        when(reader.read("article", sha)).thenReturn(article);
        var comments = mock(PrivateCommentSource.class);
        when(comments.read(1L, 22L)).thenReturn(new PrivateCommentSource.Text("先取号，再等通知。", false));
        var model = mock(ChatModel.class);
        var reply = new AssistantMessage("{\"text\":\"到柜台取号。\",\"ref\":1}\n");
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(reply)))));
        var svc = new RagQueryService(mock(VectorStore.class), ObservedModel.client(model, "default"),
                mock(RagIndexService.class), posts, new PublicFeedRevision(posts), reader, new ObjectMapper(), comments);
        ReflectionTestUtils.setField(svc, "focusedClient", ObservedModel.client(model, "quick"));
        ReflectionTestUtils.setField(svc, "balancedClient", ObservedModel.client(model, "low"));
        var settings = new AiPolicySettings();
        settings.setRouteSummaries(routing);
        settings.setLedger("");
        var results = new ArrayList<AiTrace.Request>();
        var trace = new AiTrace("reader", results::add, new AiPricing(Set.of()));
        trace.protect(new AiPolicy(settings));
        try (var ignored = trace.bind()) {
            var events = svc.answerForReader(1L, question, signed ? sha : null, true,
                    prior ? List.of("第一步在哪取号？") : List.of(), focus).collectList().block(Duration.ofSeconds(4));
            assertNotNull(events);
            assertTrue(events.stream().anyMatch(e -> "claim".equals(e.type())), question);
        } finally {
            trace.finish();
        }
        var record = results.getFirst();
        assertEquals(List.of(expected), record.calls().stream().map(AiTrace.Call::route).toList(), question);
        if (!signed || prior || focus != null) assertEquals(1, record.cache().get("bypass"));
    }
}

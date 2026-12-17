package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.llm.rag.DiscussionWriter.Entry;
import com.tongji.llm.rag.DiscussionWriter.Point;
import com.tongji.llm.rag.DiscussionWriter.Source;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiscussionClockTest {
    @Test
    void acceptsEquivalentTimesAndRejectsTimesMissingFromTheCitations() {
        var source = List.of(new Source("1", "开门时有旧书，末班车是17:20。", false));
        assertTrue(DiscussionWriter.hasSupportedTimes(new Point("reader", "末班车是下午五点二十分。", source)));
        assertTrue(DiscussionWriter.hasSupportedTimes(new Point("reader", "有两点建议。", source)));
        assertTrue(DiscussionWriter.hasSupportedTimes(new Point("reader", "纸质地图一点也不难用。", source)));
        assertFalse(DiscussionWriter.hasSupportedTimes(new Point("reader", "九点钟和9:00去挑书。", source)));
        assertFalse(DiscussionWriter.hasSupportedTimes(new Point("reader", "上午五点二十分有车。", source)));
        assertFalse(DiscussionWriter.hasSupportedTimes(new Point("reader", "凌晨五点二十分有车。", source)));
        assertFalse(DiscussionWriter.hasSupportedTimes(new Point("reader", "上午一点也不开门。", source)));
    }

    @Test
    void editsOneUnsupportedTimeAndPreservesOtherVerifiedPoints() {
        var client = mock(ChatClient.class);
        var draft = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var review = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var firstResponse = mock(ChatClient.StreamResponseSpec.class);
        var secondResponse = mock(ChatClient.StreamResponseSpec.class);
        when(client.prompt()).thenReturn(draft, review);
        when(draft.stream()).thenReturn(firstResponse);
        when(review.stream()).thenReturn(secondResponse);
        when(firstResponse.content()).thenReturn(Flux.just("""
                {"points":[{"kind":"reader","text":"九点有旧书。","a":1},
                {"kind":"author","text":"只在下雨时用东边展棚。","a":2}]}
                """));
        when(secondResponse.content()).thenReturn(Flux.just("{\"text\":\"开门时有旧书。\"}"));
        var points = new DiscussionWriter(new ObjectMapper(), client).summarize(List.of(
                new Entry("1", "1", null, false, "开门时有旧书。"),
                new Entry("2", "2", null, true, "只在下雨时用东边展棚。")));
        assertEquals(List.of("开门时有旧书。", "只在下雨时用东边展棚。"),
                points.stream().map(Point::text).toList());
        verify(client, times(2)).prompt();
    }

    @Test
    void preservesVerifiedPointsWhenNoTimeRemainsForReview() {
        var client = mock(ChatClient.class);
        var writer = new DiscussionWriter(new ObjectMapper(), client);
        var unsupported = new Point("reader", "九点有旧书。",
                List.of(new Source("1", "开门时有旧书。", false)));
        var verified = new Point("author", "只在下雨时用东边展棚。",
                List.of(new Source("2", "只在下雨时用东边展棚。", true)));

        var result = writer.reviewTimes(client, List.of(unsupported, verified), System.nanoTime())
                .block(Duration.ofSeconds(1));

        assertEquals(List.of(verified), result);
        verifyNoInteractions(client);
    }

    @Test
    void preservesVerifiedPointsWhenReviewExhaustsTheRemainingTime() {
        var client = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var response = mock(ChatClient.StreamResponseSpec.class);
        when(client.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(response);
        when(response.content()).thenReturn(Flux.never());
        var writer = new DiscussionWriter(new ObjectMapper(), client);
        var unsupported = new Point("reader", "九点有旧书。",
                List.of(new Source("1", "开门时有旧书。", false)));
        var verified = new Point("author", "只在下雨时用东边展棚。",
                List.of(new Source("2", "只在下雨时用东边展棚。", true)));

        long deadlineNanos = System.nanoTime() + Duration.ofMillis(250).toNanos();
        var result = writer.reviewTimes(client, List.of(unsupported, verified), deadlineNanos)
                .block(Duration.ofSeconds(3));

        assertEquals(List.of(verified), result);
        verify(client).prompt();
    }
}

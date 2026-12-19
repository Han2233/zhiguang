package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import javax.net.ssl.SSLHandshakeException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ModelStreamTest {
    private static final Duration LIMIT = Duration.ofSeconds(8);

    @Test
    void realStreamingAdapterRetriesInitial503OnlyAfterRevalidation() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var checks = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (requests.size() == 1) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var client = new FocusedChat(null, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "local-fixture", true).balanced();
            ModelStream.start(() -> client.prompt().user("重试").options(DeepSeekChatOptions.builder()
                            .model("deepseek-flash").build()).stream().content(),
                    () -> { assertEquals(1, requests.size()); checks.incrementAndGet(); })
                    .collectList().block(LIMIT);
            assertEquals(1, checks.get());
            assertEquals(2, requests.size());
            for (String request : requests) {
                var body = new ObjectMapper().readTree(request);
                assertEquals("low", body.path("reasoning_effort").asText());
                assertTrue(body.path("stream").asBoolean());
                assertFalse(body.has("thinking"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void brokenPrefixIsNeverReplayedOrJoined() {
        var calls = new AtomicInteger();
        var stream = ModelStream.start(() -> {
            calls.incrementAndGet();
            return Flux.just("{").concatWith(Flux.error(new ConnectException()));
        }, () -> fail("no retry"));
        assertEquals(List.of("{", "error"), stream.onErrorReturn("error").collectList().block(LIMIT));
        assertEquals(1, calls.get());
    }

    @Test
    void retryIsBoundedAndRechecksCurrentAccess() {
        var calls = new AtomicInteger();
        var checks = new AtomicInteger();
        for (boolean revoked : List.of(false, true)) {
            calls.set(0);
            var out = ModelStream.start(() -> {
                calls.incrementAndGet();
                return Flux.error(new ConnectException());
            }, () -> {
                checks.incrementAndGet();
                if (revoked) throw new CommunityLibrary.SourceChanged();
            });
            assertEquals(List.of("error"), out.onErrorReturn("error").collectList().block(LIMIT));
            assertEquals(revoked ? 1 : 2, calls.get());
        }
        assertEquals(2, checks.get());
    }

    @Test
    void retriesOnlyEarlyPeerCloseAndNeverRetriesUntrustedCertificates() {
        var calls = new AtomicInteger();
        for (String message : List.of("Remote host terminated the handshake", "PKIX path validation failed")) {
            calls.set(0);
            var stream = ModelStream.start(() -> calls.incrementAndGet() == 1
                    ? Flux.error(new SSLHandshakeException(message)) : Flux.just("response"), () -> {});
            boolean closed = message.startsWith("Remote");
            assertEquals(closed ? "response" : "error", stream.onErrorReturn("error").blockLast(LIMIT));
            assertEquals(closed ? 2 : 1, calls.get());
        }
    }

    @Test
    void cancellingDuringBackoffDoesNotResubmit() {
        var calls = new AtomicInteger();
        var stream = ModelStream.start(() -> {
            calls.incrementAndGet();
            return Flux.error(new ConnectException());
        }, () -> fail("cancelled"));
        var subscription = stream.subscribe();
        subscription.dispose();
        reactor.core.publisher.Mono.delay(Duration.ofMillis(700)).block(LIMIT);
        assertEquals(1, calls.get());
    }

    @Test
    void followUpsAndSourceChecksKeepTheDefaultReasoningBudget() {
        var full = org.mockito.Mockito.mock(org.springframework.ai.chat.client.ChatClient.class);
        var low = org.mockito.Mockito.mock(org.springframework.ai.chat.client.ChatClient.class);
        var fast = org.mockito.Mockito.mock(org.springframework.ai.chat.client.ChatClient.class);
        assertSame(full, FocusedChat.route(full, low, fast, 1, false, false));
        assertSame(full, FocusedChat.route(full, low, fast, 0, true, false));
        assertSame(low, FocusedChat.route(full, low, fast, 0, false, true));
        assertSame(fast, FocusedChat.route(full, low, fast, 0, false, false));
        assertSame(full, FocusedChat.route(full, null, null, 0, false, false));
    }

    @ParameterizedTest
    @ValueSource(ints = {400,401,403,408,429,500,503,504})
    void doesNotRetryOtherErrorsOrServerSpecifiedBackoff(int status) {
        var headers = new HttpHeaders();
        if (status == 503) headers.add("Retry-After", "30");
        var failure = WebClientResponseException.create(status, "", headers, null, null);
        var calls = new AtomicInteger();
        var stream = ModelStream.start(() -> {
            calls.incrementAndGet();
            return Flux.error(failure);
        }, () -> fail("no retry"));
        assertThrows(WebClientResponseException.class, () -> stream.blockLast(LIMIT));
        assertEquals(1, calls.get());
    }
}

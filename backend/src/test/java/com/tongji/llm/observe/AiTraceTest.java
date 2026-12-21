package com.tongji.llm.observe;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AiTraceTest {
    private final List<AiTrace.Request> rows = new CopyOnWriteArrayList<>();
    private final AiPricing pricing = new AiPricing(Set.of("2026-12-21"));
    private final AiTrace trace = new AiTrace("reader", rows::add, pricing);

    @Test void tariffsRetainFractionalCostsAndTreatIncompleteUsageAsUnknown() {
        var peak = pricing.rate("deepseek-flash", Instant.parse("2026-12-18T01:00:00Z"));
        var regular = pricing.rate("deepseek-flash", Instant.parse("2026-12-18T04:00:00Z"));
        assertEquals(new BigDecimal("0.00035236"), regular.estimate(50, 18, 80));
        assertEquals(new BigDecimal("0.00070472"), peak.estimate(50, 18, 80));
        assertEquals(regular, pricing.rate("deepseek-flash", Instant.parse("2026-12-19T01:00:00Z")));
        assertEquals(regular, pricing.rate("deepseek-flash", Instant.parse("2026-12-21T01:00:00Z")));
        assertNull(regular.estimate(50, null, 80));
        assertNull(regular.estimate(50, 51, 80));
        assertNull(pricing.rate("other", Instant.now()));
    }

    @Test void traceSurvivesSchedulerHopAndIgnoresStatusAndPrivateContent() throws Exception {
        try (var scope = trace.bind()) {
            assertSame(trace, AiTrace.current());
            trace.stream(Flux.deferContextual(context -> {
                assertSame(trace, AiTrace.from(context));
                assertFalse(AiTrace.current().enabled());
                return Flux.just("progress", "delta", "claim", "done");
            }).subscribeOn(Schedulers.boundedElastic()), type -> trace.event(type, "PRIVATE CONTENT"))
                    .blockLast(Duration.ofSeconds(3));
        }
        assertFalse(AiTrace.current().enabled());
        trace.finish();
        assertEquals(1, rows.size());
        var row = rows.getFirst();
        assertTrue(row.firstTextMs() <= row.firstVerifiedMs());
        assertFalse(new ObjectMapper().writeValueAsString(row).contains("PRIVATE"));
    }

    @Test void cancelledStreamsDoNotEmitSuccessOrInventFreeCalls() {
        var attempt = trace.call("draft", "quick", "deepseek-flash");
        var subscriber = trace.stream(Flux.just("progress").concatWith(Flux.never()),
                t -> trace.event(t, "checking")).subscribe();
        subscriber.dispose();
        attempt.end("success");
        trace.finish();
        assertEquals(1, rows.size());
        var row = rows.getFirst();
        assertEquals("cancelled", row.outcome());
        assertNull(row.firstTextMs());
        assertNull(row.calls().getFirst().costCny());
        assertEquals("interrupted", row.calls().getFirst().result());
    }

    @Test void cancelledAndConcurrentRequestsRemainIndependent() {
        Flux.range(0, 60).flatMap(i -> {
            var t = new AiTrace("search", rows::add, pricing);
            return t.stream(Flux.deferContextual(ctx -> {
                AiTrace.from(ctx).call("draft", "default", "deepseek-flash").end("success");
                return Flux.just("claim");
            }).subscribeOn(Schedulers.parallel()), type -> t.event(type, "ok")).doOnComplete(t::finish);
        }, 8).blockLast(Duration.ofSeconds(5));
        assertEquals(60, rows.size());
        assertEquals(60, rows.stream().map(AiTrace.Request::requestId).distinct().count());
        assertTrue(rows.stream().allMatch(r -> r.calls().size() == 1 && r.calls().getFirst().seq() == 1));
    }

    @Test void servletOnlyTagsGenerationAndUsesNoDynamicMetricLabels() throws Exception {
        var registry = new SimpleMeterRegistry();
        var filter = new AiObservations(registry, true, Set.of());
        var response = new MockHttpServletResponse();
        var request = new MockHttpServletRequest("POST", "/api/v1/knowposts/123/qa/answer");
        request.addHeader("X-AI-Request-Id", "forged");
        filter.doFilter(request, response, (req, res) -> {
            AiTrace.current().call("draft", "default", "deepseek-flash").end("timeout");
            response.setStatus(429);
        });
        assertTrue(response.getHeader("X-AI-Request-Id").matches("[a-f0-9]{32}"));
        assertEquals(1, registry.get("zhiguang.ai.requests").tag("outcome", "busy").timer().count());
        assertEquals(1, registry.get("zhiguang.ai.cost.unknown").counter().count());
        assertTrue(registry.getMeters().stream().noneMatch(m -> m.getId().toString().contains("123")));
        assertFalse(AiTrace.current().enabled());
        var disabled = new AiObservations(registry, false, Set.of());
        var blank = new MockHttpServletResponse();
        disabled.doFilter(request, blank, (req, res) -> assertFalse(AiTrace.current().enabled()));
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/knowposts"), blank,
                (req, res) -> assertFalse(AiTrace.current().enabled()));
        assertNull(blank.getHeader("X-AI-Request-Id"));
    }

    @Test void turningOffExportDoesNotDisableAdmissionForReadersWritersOrJobs() throws Exception {
        var registry = new SimpleMeterRegistry();
        var filter = new AiObservations(registry, false, Set.of());
        var settings = new AiPolicySettings();
        settings.setLedger("");
        org.springframework.test.util.ReflectionTestUtils.setField(filter, "policy", new AiPolicy(settings));
        for (var path : List.of("assistant/answers", "knowposts/description/suggest",
                "knowposts/17/qa/answer", "knowposts/17/comments/summary", "knowposts/17/qa/stream")) {
            var request = new MockHttpServletRequest(path.endsWith("/stream") ? "GET" : "POST", "/api/v1/" + path);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> assertTrue(AiTrace.current().governed()));
            assertNull(response.getHeader("X-AI-Request-Id"));
        }
        assertTrue(filter.job(1, 1, 0).governed());
        assertTrue(registry.getMeters().isEmpty());
    }

    @Test void cachedResultsCostNothingAndFailuresAreSafeEvenIfExporterFails() throws Exception {
        trace.time("retrieval", () -> "private data");
        trace.fallback(new java.net.ConnectException("private url"));
        trace.finish();
        assertEquals("fallback", rows.getFirst().outcome());
        assertEquals("connection", rows.getFirst().reason());
        assertTrue(rows.getFirst().calls().isEmpty());
        assertFalse(new ObjectMapper().writeValueAsString(rows).contains("private"));
        var broken = new AiTrace("reader", row -> { throw new IllegalStateException(); }, pricing);
        assertEquals("ok", broken.stream(Flux.just("ok"), s -> broken.event("claim", s)).blockLast());
    }

    @Test void eachPublicLeaseCorrelatesWithoutCountingPreviousModelAttemptsAgain() {
        var observations = new AiObservations(new SimpleMeterRegistry(), true, Set.of()) {
            @Override void publish(AiTrace.Request row) { rows.add(row); }
        };
        for (long generation : List.of(1L, 2L)) {
            var lease = observations.job(12345678L, generation, System.currentTimeMillis() - 100);
            lease.call("draft", "default", "deepseek-flash").end("success");
            lease.finish();
        }
        assertEquals(rows.getFirst().operation(), rows.getLast().operation());
        assertNotEquals(rows.getFirst().requestId(), rows.getLast().requestId());
        assertEquals(2, rows.getLast().attempt());
        assertTrue(rows.stream().allMatch(row -> row.stagesMs().get("queue") >= 90 && row.calls().size() == 1));
    }

    @Test void realSdkPreservesUsageAcrossDraftReviewAndSyncRetry() throws Exception {
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sent = new AtomicInteger();
        http.createContext("/", exchange -> {
            try (exchange) {
                var body = new ObjectMapper().readTree(exchange.getRequestBody());
                boolean stream = body.path("stream").asBoolean();
                if (sent.incrementAndGet() == 3) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                String json = """
                        {"id":"test","model":"deepseek-flash","created":1,"object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":50,"completion_tokens":80,"total_tokens":130,"prompt_tokens_details":{"cached_tokens":18}}}
                        """.strip();
                if (!stream) json = json.replace("stop", "length");
                if (stream) json = "data: " + json.replace("\"message\"", "\"delta\"") + "\n\ndata: [DONE]\n\n";
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(json.getBytes(StandardCharsets.UTF_8));
            }
        });
        http.start();
        try (var ignored = trace.bind()) {
            var api = DeepSeekApi.builder().baseUrl("http://127.0.0.1:" + http.getAddress().getPort())
                    .apiKey("test-only").restClientBuilder(RestClient.builder()
                            .requestFactory(ObservedModel.attempts())).build();
            var chat = ObservedModel.client(DeepSeekChatModel.builder().deepSeekApi(api)
                    .retryTemplate(RetryTemplate.builder().maxAttempts(2).build()).build(), "quick");
            var options = DeepSeekChatOptions.builder().model("deepseek-flash").build();
            for (boolean review : List.of(false, true)) {
                var stream = chat.prompt().user("test").options(options).stream().content();
                if (review) stream = stream.contextWrite(AiTrace::review);
                assertEquals("ok", stream.contextWrite(trace::attach).blockLast(Duration.ofSeconds(5)));
            }
            assertTrue(trace.reusable());
            trace.repair();
            assertEquals("ok", chat.prompt().user("test").options(options).call().content());
            assertFalse(trace.reusable());
            trace.outcome("error", "invalid_answer");
        } finally {
            trace.finish();
            http.stop(0);
        }
        var calls = rows.getFirst().calls();
        assertEquals("output_limit", rows.getFirst().reason());
        assertEquals("length", calls.getLast().finish());
        assertEquals("stop", calls.getFirst().finish());
        assertEquals(4, sent.get());
        assertEquals(sent.get(), calls.size(), calls.toString());
        assertEquals(List.of("draft","review","repair","repair"), calls.stream().map(AiTrace.Call::phase).toList());
        assertEquals("upstream_5xx", calls.get(2).result());
        assertNull(calls.get(2).input());
        for (int i : List.of(0, 1, 3)) {
            assertEquals(50, calls.get(i).input());
            assertEquals(18, calls.get(i).cached());
            assertEquals(80, calls.get(i).output());
            assertNotNull(calls.get(i).costCny());
        }
    }
}

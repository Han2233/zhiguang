package com.tongji.llm.observe;

import com.tongji.auth.token.JwtService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.Jwt;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiMonitorTest {
    private final AiMonitor monitor = new AiMonitor();

    @Test
    void aggregatesOnlySupportedCacheCountersInsideSelectedWindow() {
        monitor.completed(new AiTrace.Request(1, "old", Instant.now().minusSeconds(1800).toString(), "reader",
                "success", "none", 10L, null, null, Map.of(), List.of(), null, 0, Map.of("summary_hit", 3)));
        var trace = new AiTrace("reader", monitor::completed, null);
        for (String event : List.of("summary_hit", "summary_hit", "summary_join", "evidence_miss", "invalid")) {
            trace.cache(event);
        }
        trace.cache(null);
        trace.finish();
        trace.cache("summary_hit");
        AiTrace.OFF.cache("summary_hit");


        var quarterHour = monitor.snapshot(15);
        var recent = Map.of("summary_hit", 2, "summary_join", 1, "evidence_miss", 1);
        assertEquals(recent, quarterHour.cache());
        assertEquals(recent, quarterHour.recent().getFirst().cache());
        assertEquals(Map.of("summary_hit", 5, "summary_join", 1, "evidence_miss", 1), monitor.snapshot(60).cache());
    }

    @Test
    void onlyAllowlistedAccessTokensWithMatchingIdentityCanReadMonitor() {
        var tokens = mock(JwtService.class, CALLS_REAL_METHODS);
        var controller = new AiMonitorController(tokens, monitor, Set.of(17L), true);
        var admin = jwt("17", 17L, "access");

        assertTrue(check(controller.access(admin), 200).allowed());
        assertEquals(0, check(controller.snapshot(admin, 60), 200).requests());
        check(controller.snapshot(admin, 7), 400);

        assertFalse(check(controller.access(null), 200).allowed());
        check(controller.snapshot(null, 60), 401);
        for (Jwt denied : List.of(jwt("17", 17L, "refresh"), jwt("15", 15L, "access"),
                jwt("15", 17L, "access"), jwt("17", "malformed", "access"))) {
            assertFalse(check(controller.access(denied), 200).allowed());
            assertNull(check(controller.snapshot(denied, 60), 403));
        }

        var disabled = new AiMonitorController(tokens, monitor, Set.of(17L), false);
        assertFalse(check(disabled.access(admin), 200).allowed());
        check(disabled.snapshot(admin, 60), 403);
        var unconfigured = new AiMonitorController(tokens, monitor, Set.of(), true);
        check(unconfigured.snapshot(admin, 60), 403);
    }

    @Test
    void filtersTimeWindowsAndCountsMissingUsageAndCostSeparately() {
        Instant now = Instant.now();
        record("old", now.minusSeconds(7200), "error", 100, null, List.of());
        record("slow", now.minusSeconds(1200), "busy", 40, null, List.of());
        var billed = new AiTrace.Call(1, "draft", "quick", 90, 10L, "success",
                100, 25, 50, new BigDecimal("0.0012"), "flash_offpeak", "stop");
        var unknown = new AiTrace.Call(2, "review", "quick", 20, null, "cancelled",
                50, null, null, null, "flash_offpeak", null);
        record("verified", now.minusSeconds(5), "success", 200, 12L, List.of(billed, unknown));

        var quarterHour = monitor.snapshot(15);
        assertEquals(1, quarterHour.requests());
        assertEquals(0, quarterHour.errors());
        assertEquals(12L, quarterHour.firstTextP50());
        assertEquals(200L, quarterHour.totalP95());
        assertEquals(2, quarterHour.calls());
        assertEquals(150L, quarterHour.tokens());
        assertEquals(1, quarterHour.missingUsage());
        assertEquals(1, quarterHour.missingCost());
        assertEquals(new BigDecimal("0.0012"), quarterHour.costCny());
        assertEquals(2, monitor.snapshot(60).requests());
        assertEquals(1, monitor.snapshot(60).errors());
        assertEquals(3, monitor.snapshot(1440).requests());
    }

    @Test
    void boundedHistoryReportsTruncationAndLimitsTheLatestRows() {
        Instant now = Instant.now();
        for (int n = 0; n <= AiMonitor.CAPACITY; n++) {
            record("row-" + n, now, "success", n, null, List.of());
        }
        var snapshot = monitor.snapshot(15);
        assertEquals(AiMonitor.CAPACITY, snapshot.requests());
        assertTrue(snapshot.truncated());
        assertEquals(50, snapshot.recent().size());
        assertEquals("row-" + AiMonitor.CAPACITY, snapshot.recent().getFirst().requestId());
        assertEquals("row-" + (AiMonitor.CAPACITY - 49), snapshot.recent().getLast().requestId());
    }

    @Test
    void servletRequestAndPublicJobEachFinishExactlyOnce() throws Exception {
        var observations = new AiObservations(new SimpleMeterRegistry(), true, Set.of(), monitor);
        var response = new MockHttpServletResponse();
        var request = new MockHttpServletRequest("POST", "/api/v1/knowposts/22/qa/answer");
        var job = observations.job(17L, 1L, System.currentTimeMillis());
        assertEquals(1, monitor.snapshot(15).active());
        observations.doFilter(request, response, (req, res) -> {
            assertEquals(2, monitor.snapshot(15).active());
            response.setStatus(429);
        });
        assertEquals(1, monitor.snapshot(15).active());
        assertEquals(1, monitor.snapshot(15).errors());
        assertEquals(response.getHeader("X-AI-Request-Id"),
                monitor.snapshot(15).recent().getFirst().requestId());

        job.finish();
        job.finish();
        observations.doFilter(new MockHttpServletRequest("GET", "/api/v1/ai-monitor"), response,
                (req, res) -> assertEquals(0, monitor.snapshot(15).active()));
        var snapshot = monitor.snapshot(15);
        assertEquals(0, snapshot.active());
        assertEquals(2, snapshot.requests());
        assertEquals("public_comment", snapshot.recent().getFirst().entry());
    }

    private void record(String id, Instant at, String outcome, long duration, Long first, List<AiTrace.Call> calls) {
        monitor.started();
        monitor.completed(new AiTrace.Request(1, id, at.toString(), "reader", outcome, "none",
                duration, first, null, Map.of(), calls, null, 0));
    }

    private static Jwt jwt(String subject, Object id, String type) {
        return Jwt.withTokenValue("fixture").header("alg", "RS256").subject(subject)
                .claim("uid", id).claim("token_type", type).build();
    }

    private static <T> T check(ResponseEntity<T> response, int status) {
        assertEquals(status, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        return response.getBody();
    }
}

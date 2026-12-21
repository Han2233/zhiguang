package com.tongji.llm.observe;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** One correlation id per generation request, including requests rejected before SSE starts. */
@Component
@Order(-101)
public class AiObservations extends OncePerRequestFilter {
    private static final Pattern READER = Pattern.compile("/api/v1/knowposts/[^/]+/qa/answer");
    private static final Pattern LEGACY = Pattern.compile("/api/v1/knowposts/[^/]+/qa/stream");
    private static final Pattern DISCUSSION = Pattern.compile("/api/v1/knowposts/[^/]+/comments/summary");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final boolean enabled;
    private final AiPricing pricing;
    private final MeterRegistry meters;
    private final AiMonitor monitor;
    @Autowired(required = false)
    private AiPolicy policy;

    public AiObservations(MeterRegistry meters, boolean enabled, Set<String> holidays) {
        this(meters, enabled, holidays, new AiMonitor());
    }

    @Autowired
    AiObservations(MeterRegistry meters,
                   @Value("${zhiguang.ai.observation.enabled:true}") boolean enabled,
                   @Value("${zhiguang.ai.observation.holidays:}") Set<String> holidays, AiMonitor monitor) {
        this.monitor = monitor;
        this.meters = meters;
        this.enabled = enabled;
        this.pricing = new AiPricing(holidays);
    }

    private String entry(HttpServletRequest request) {
        if (!enabled && policy == null) return null;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if ("GET".equals(request.getMethod()) && LEGACY.matcher(path).matches()) return "legacy";
        if (!"POST".equals(request.getMethod())) return null;
        if ("/api/v1/assistant/answers".equals(path)) return "search";
        if ("/api/v1/knowposts/description/suggest".equals(path)) return "writing";
        if (READER.matcher(path).matches()) return "reader";
        if (DISCUSSION.matcher(path).matches()) return "discussion";
        return null;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String name = entry(request);
        if (name == null) {
            chain.doFilter(request, response);
            return;
        }
        var trace = start(name);
        if (enabled) response.setHeader("X-AI-Request-Id", trace.id());
        try (var scope = trace.bind()) {
            chain.doFilter(request, response);
        } catch (RuntimeException | IOException | ServletException failure) {
            trace.failed(failure);
            trace.finish();
            throw failure;
        } finally {
            if (!trace.streaming() || !request.isAsyncStarted()) {
                trace.http(response.getStatus());
                trace.finish();
            }
        }
    }

    public AiTrace job(long taskId, long generation, long readyAt) {
        if (!enabled && policy == null) return AiTrace.OFF;
        var trace = start("public_comment");
        trace.job(taskId, generation, readyAt);
        return trace;
    }

    private AiTrace start(String entry) {
        if (enabled) monitor.started();
        var trace = new AiTrace(entry, enabled ? this::publish : ignored -> {}, pricing);
        if (policy != null) trace.protect(policy);
        return trace;
    }

    void publish(AiTrace.Request row) {
        monitor.completed(row);
        try {
            LoggerFactory.getLogger("zhiguang.ai").info("AI_OBS {}", JSON.writeValueAsString(row));
        } catch (Exception ignored) {
            meters.counter("zhiguang.ai.export.errors").increment();
        }
        String entry = row.entry();
        meters.timer("zhiguang.ai.requests", "entry", entry, "outcome", row.outcome())
                .record(row.totalMs(), TimeUnit.MILLISECONDS);
        if (!"none".equals(row.reason())) meters.counter("zhiguang.ai.reasons", "entry", entry,
                "reason", row.reason()).increment();
        row.cache().forEach((event, count) -> meters.counter("zhiguang.ai.cache",
                "entry", entry, "event", event).increment(count));
        row.stagesMs().forEach((stage, ms) -> timer(entry, stage, ms));
        timer(entry, "first_text", row.firstTextMs());
        timer(entry, "first_verified", row.firstVerifiedMs());
        for (var call : row.calls()) {
            meters.timer("zhiguang.ai.calls", "entry", entry, "phase", call.phase(),
                    "route", call.route(), "result", call.result()).record(call.ms(), TimeUnit.MILLISECONDS);
            if (call.input() != null) tokens(entry, "input", call.input());
            if (call.output() != null) tokens(entry, "output", call.output());
            if (call.cached() != null) tokens(entry, "cached", call.cached());
            if (call.input() == null || call.output() == null)
                meters.counter("zhiguang.ai.usage.unknown", "entry", entry).increment();
            if (call.costCny() == null) meters.counter("zhiguang.ai.cost.unknown", "entry", entry).increment();
            else meters.counter("zhiguang.ai.cost.cny", "entry", entry).increment(call.costCny().doubleValue());
        }
    }

    private void tokens(String entry, String kind, int count) {
        meters.counter("zhiguang.ai.tokens", "entry", entry, "kind", kind).increment(count);
    }

    private void timer(String entry, String name, Long ms) {
        if (ms != null) meters.timer("zhiguang.ai.stages", "entry", entry, "stage", name)
                .record(ms, TimeUnit.MILLISECONDS);
    }
}

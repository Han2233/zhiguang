package com.tongji.llm.observe;

import com.tongji.llm.dispatch.AiDispatch;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Single instance. Keep only numeric observations and application-defined codes. */
@Component
final class AiMonitor {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiDispatch dispatch;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiPolicy policy;
    static final int CAPACITY = 2_000;
    private static final long DAY = 86_400_000L;
    private final ArrayDeque<Row> history = new ArrayDeque<>();
    private int active;
    private long evictedAt = -1;

    record Row(String requestId, long at, String entry, String outcome, String reason,
               long totalMs, Long firstTextMs, Long firstVerifiedMs, Map<String, Long> stagesMs,
               List<AiTrace.Call> calls, Map<String, Integer> cache) {
        Row(String requestId, long at, String entry, String outcome, String reason,
            long totalMs, Long firstTextMs, Long firstVerifiedMs, Map<String, Long> stagesMs, List<AiTrace.Call> calls) {
            this(requestId, at, entry, outcome, reason, totalMs, firstTextMs, firstVerifiedMs, stagesMs, calls, Map.of());
        }
    }
    record Snapshot(long asOf, boolean truncated, int active, int requests, int errors,
                    Long firstTextP50, Long totalP95, int calls, long tokens, int missingUsage,
                    BigDecimal costCny, int missingCost, List<Row> recent, AiDispatch.Snapshot dispatch, Map<String, Integer> cache,
                    AiPolicy.Snapshot protection) {
        Snapshot(long asOf, boolean truncated, int active, int requests, int errors,
                 Long firstTextP50, Long totalP95, int calls, long tokens, int missingUsage,
                 BigDecimal costCny, int missingCost, List<Row> recent, AiDispatch.Snapshot dispatch, Map<String, Integer> cache) {
            this(asOf, truncated, active, requests, errors, firstTextP50, totalP95, calls, tokens,
                    missingUsage, costCny, missingCost, recent, dispatch, cache, null);
        }

        Snapshot(long asOf, boolean truncated, int active, int requests, int errors,
                 Long firstTextP50, Long totalP95, int calls, long tokens, int missingUsage,
                 BigDecimal costCny, int missingCost, List<Row> recent, AiDispatch.Snapshot dispatch) {
            this(asOf, truncated, active, requests, errors, firstTextP50, totalP95, calls, tokens,
                    missingUsage, costCny, missingCost, recent, dispatch, Map.of());
        }

        Snapshot(long asOf, boolean truncated, int active, int requests, int errors,
                 Long firstTextP50, Long totalP95, int calls, long tokens, int missingUsage,
                 BigDecimal costCny, int missingCost, List<Row> recent) {
            this(asOf, truncated, active, requests, errors, firstTextP50, totalP95, calls, tokens,
                    missingUsage, costCny, missingCost, recent, null);
        }
    }

    synchronized void started() { active++; }

    synchronized void completed(AiTrace.Request record) {
        active = Math.max(0, active - 1);
        long now = System.currentTimeMillis();
        prune(now);
        if (history.size() == CAPACITY) evictedAt = Math.max(evictedAt, history.removeFirst().at());
        history.addLast(new Row(record.requestId(), Instant.parse(record.at()).toEpochMilli(),
                record.entry(), record.outcome(), record.reason(), record.totalMs(), record.firstTextMs(),
                record.firstVerifiedMs(), Map.copyOf(record.stagesMs()), List.copyOf(record.calls()), Map.copyOf(record.cache())));
    }

    private void prune(long now) {
        while (!history.isEmpty() && history.getFirst().at() < now - DAY) history.removeFirst();
    }

    Snapshot snapshot(int minutes) {
        long now = System.currentTimeMillis();
        long cutoff = now - minutes * 60_000L;
        List<Row> all;
        int running;
        boolean truncated;
        synchronized (this) {
            prune(now);
            all = List.copyOf(history);
            running = active;
            truncated = evictedAt >= cutoff;
        }
        // Do not hold the publisher lock while computing percentiles or serializing JSON.
        var recent = new ArrayList<Row>();
        int count = 0, errors = 0, calls = 0, textCount = 0, missingUsage = 0, missingCost = 0;
        long tokens = 0;
        long[] first = new long[all.size()], total = new long[all.size()];
        var cost = BigDecimal.ZERO;
        var cache = new LinkedHashMap<String, Integer>();
        for (Row row : all.reversed()) {
            if (row.at() < cutoff) continue;
            if (recent.size() < 50) recent.add(row);
            row.cache().forEach((event, n) -> cache.merge(event, n, Integer::sum));
            total[count++] = row.totalMs();
            if (row.firstTextMs() != null) first[textCount++] = row.firstTextMs();
            if ("error".equals(row.outcome()) || "busy".equals(row.outcome())) errors++;
            for (var call : row.calls()) {
                calls++;
                if (call.input() == null || call.output() == null) missingUsage++;
                else tokens += (long) call.input() + call.output();
                if (call.costCny() == null) missingCost++;
                else cost = cost.add(call.costCny());
            }
        }
        return new Snapshot(now, truncated, running, count, errors, percentile(first, textCount, 0.50),
                percentile(total, count, 0.95), calls, tokens, missingUsage, cost, missingCost, recent,
                dispatch == null ? null : dispatch.snapshot(), Map.copyOf(cache), policy == null ? null : policy.snapshot());
    }

    private static Long percentile(long[] values, int count, double p) {
        if (count == 0) return null;
        Arrays.sort(values, 0, count);
        return values[(int) Math.ceil(count * p) - 1];
    }
}

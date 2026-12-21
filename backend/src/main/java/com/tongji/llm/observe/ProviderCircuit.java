package com.tongji.llm.observe;

import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;

/** All reasoning modes use one upstream. A retry on a different mode must obey the same outage. */
final class ProviderCircuit {
    private final AiPolicySettings settings;
    private final Clock clock;
    private final ArrayDeque<Long> failures = new ArrayDeque<>();
    private long epoch;
    private long until;
    private boolean probing;

    ProviderCircuit(AiPolicySettings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    synchronized String state() {
        if (until == 0) return "closed";
        return clock.millis() < until ? "open" : "half_open";
    }

    synchronized long enter() {
        if (until != 0) {
            if (clock.millis() < until || probing) return -1;
            probing = true;
        }
        return epoch;
    }

    /** null means client cancellation or a local denial. Never close a newer outage from a late response. */
    synchronized void finish(long stamp, String result, Throwable error) {
        if (stamp != epoch) return;
        long now = clock.millis();
        boolean probe = probing;
        probing = false;
        if (result == null) return;
        if ("success".equals(result)) {
            if (probe) {
                until = 0;
                failures.clear();
                epoch++;
            }
            return;
        }
        boolean throttle = "rate_limit".equals(result);
        boolean outage = switch (result) {
            case "first_text_timeout", "stream_timeout", "timeout", "upstream_5xx", "connection", "tls" -> true;
            default -> false;
        };
        if (!throttle && !outage && !"auth".equals(result)) return;
        while (!failures.isEmpty() && now - failures.getFirst() >= settings.getWindowMs()) failures.removeFirst();
        failures.add(now);
        long retryAfter = retryAfter(error);
        if (probe || throttle || "auth".equals(result) || retryAfter > 0 || failures.size() >= settings.getFailures()) {
            until = now + Math.max(settings.getCoolDownMs(), retryAfter);
            failures.clear();
            epoch++;
        }
    }

    private long retryAfter(Throwable error) {
        for (int i = 0; i < 6 && error != null; i++, error = error.getCause()) {
            if (!(error instanceof WebClientResponseException response)) continue;
            String value = response.getHeaders().getFirst("Retry-After");
            if (value == null) return 0;
            try {
                if (value.matches("[0-9]{1,10}")) return Long.parseLong(value) * 1000;
                return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                        - clock.millis();
            } catch (RuntimeException malformed) { return 0; }
        }
        return 0;
    }
}

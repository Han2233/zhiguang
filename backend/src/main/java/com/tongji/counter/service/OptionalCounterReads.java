package com.tongji.counter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** A short outage must not take an already verified article list offline. Never use for writes. */
public final class OptionalCounterReads {
    private static final Logger log = LoggerFactory.getLogger(OptionalCounterReads.class);
    private static final long PAUSE = Duration.ofSeconds(5).toNanos();
    private final LongSupplier clock;
    private boolean cooling;
    private boolean probing;
    private long failedAt;

    public OptionalCounterReads() { this(System::nanoTime); }
    OptionalCounterReads(LongSupplier clock) { this.clock = clock; }

    public <T> Optional<T> read(Supplier<T> action) {
        boolean probe;
        synchronized (this) {
            if (cooling && (probing || clock.getAsLong() - failedAt < PAUSE)) return Optional.empty();
            probe = cooling;
            if (probe) probing = true;
        }
        try {
            T result = action.get();
            if (probe) {
                synchronized (this) { cooling = false; }
            }
            return Optional.of(result);
        } catch (RedisConnectionFailureException | QueryTimeoutException unavailable) {
            synchronized (this) {
                if (!cooling || probe) {
                    log.warn("Optional interaction data unavailable ({})", unavailable.getClass().getSimpleName());
                    cooling = true;
                    failedAt = clock.getAsLong();
                }
            }
            return Optional.empty();
        } finally {
            if (probe) {
                synchronized (this) { probing = false; }
            }
        }
    }
}

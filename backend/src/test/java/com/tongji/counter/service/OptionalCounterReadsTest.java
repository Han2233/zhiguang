package com.tongji.counter.service;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class OptionalCounterReadsTest {
    @Test
    void onlyOneProbeAfterPauseAndNoResultsPassBetweenReaders() {
        var time = new AtomicLong();
        var reads = new OptionalCounterReads(time::get);
        assertTrue(reads.read(() -> { throw new QueryTimeoutException("delay"); }).isEmpty());
        assertTrue(reads.read(() -> fail("during cooldown")).isEmpty());
        time.addAndGet(Duration.ofSeconds(5).toNanos());
        assertTrue(reads.read(() -> {
            assertTrue(reads.read(() -> fail("duplicate probe")).isEmpty());
            throw new RedisConnectionFailureException("offline");
        }).isEmpty());
        assertTrue(reads.read(() -> fail("failed probe must extend cooldown")).isEmpty());
        time.addAndGet(Duration.ofSeconds(5).toNanos());
        assertEquals("first", reads.read(() -> "first").orElseThrow());
        assertEquals("second", reads.read(() -> "second").orElseThrow());
        assertThrows(IllegalStateException.class, () -> reads.read(() -> { throw new IllegalStateException(); }));
    }
}

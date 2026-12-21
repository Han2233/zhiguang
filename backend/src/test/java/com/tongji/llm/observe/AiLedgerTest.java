package com.tongji.llm.observe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class AiLedgerTest {
    @TempDir Path directory;

    @Test
    void holdsBudgetConcurrentlyAndSettlesIdempotently() {
        var ledger = new AiLedger(null, BigDecimal.ONE, Clock.systemUTC());
        var admitted = new AtomicInteger();
        IntStream.range(0, 30).parallel().forEach(i -> {
            if (ledger.reserve(cny("0.1")) != null) admitted.incrementAndGet();
        });
        assertEquals(10, admitted.get());
        assertBalance("1", ledger.status().reservedCny());

        var second = new AiLedger(null, BigDecimal.ONE, Clock.systemUTC());
        var ticket = second.reserve(cny("0.9"));
        assertNull(second.reserve(cny("0.2")));
        ticket.settle(cny("0.120000123"));
        ticket.settle(null);
        assertBalance("0.120000123", second.status().spentCny());
        assertBalance("0", second.status().reservedCny());
        assertEquals(0, second.status().unknown());
        assertNotNull(second.reserve(cny("0.5")));
    }

    @Test
    void missingUsageAndInterruptedOperationsSpendTheReservationOnce() {
        var path = directory.resolve("ledger");
        var ledger = new AiLedger(path, BigDecimal.ONE, Clock.systemUTC());
        ledger.reserve(cny("0.1")).settle(null);
        ledger.reserve(cny("0.2"));
        ledger.reserve(cny("0.25"));
        for (int restart = 0; restart < 2; restart++) {
            var newLedger = new AiLedger(path, BigDecimal.ONE, Clock.systemUTC());
            assertBalance("0.55", newLedger.status().spentCny());
            assertBalance("0", newLedger.status().reservedCny());
            assertEquals(3, newLedger.status().unknown());
            assertNull(newLedger.reserve(cny("0.46")));
        }
    }

    @Test
    void newShanghaiDayIgnoresOldTicketSettlement() {
        var path = directory.resolve("ledger");
        var clock = new ChangingClock();
        var ledger = new AiLedger(path, BigDecimal.ONE, clock);
        var yesterday = ledger.reserve(cny("0.9"));
        clock.now = Instant.parse("2026-12-20T16:00:00Z");
        var today = ledger.reserve(cny("0.8"));
        assertNotNull(today);
        yesterday.settle(cny("0.99"));
        assertBalance("0", ledger.status().spentCny());
        assertBalance("0.8", ledger.status().reservedCny());
        today.settle(cny("0.1"));
        assertBalance("0.1", new AiLedger(path, BigDecimal.ONE, clock).status().spentCny());
    }

    @Test
    void refusesToSpendWhenStorageCannotBeTrusted() throws Exception {
        var path = directory.resolve("ledger");
        Files.writeString(path, "damaged");
        assertNull(new AiLedger(path, BigDecimal.ONE, Clock.systemUTC()).reserve(cny("0.1")));
        assertEquals("damaged", Files.readString(path));

        var ledger = new AiLedger(directory.resolve("first").resolve("ledger"), BigDecimal.ONE, Clock.systemUTC());
        Files.writeString(directory.resolve("first"), "not a directory");
        assertNull(ledger.reserve(cny("0.1")));
        assertNull(ledger.reserve(cny("0.01")));
    }

    private static BigDecimal cny(String value) { return new BigDecimal(value); }

    private static void assertBalance(String expected, BigDecimal actual) {
        assertEquals(0, cny(expected).compareTo(actual), () -> "Expected " + expected + ", got " + actual);
    }

    private static final class ChangingClock extends Clock {
        Instant now = Instant.parse("2026-12-20T15:59:59Z");
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}

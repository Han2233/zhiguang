package com.tongji.llm.rag;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReadingAdmissionTest {
    private final List<Long> started = new ArrayList<>();
    private final ReadingAdmission gate = new ReadingAdmission(2, Duration.ofSeconds(2));

    private Flux<ReadingEvent> hold(long id) {
        return gate.run(id, () -> {
            started.add(id);
            return Flux.never();
        });
    }

    @Test
    void promotionIsFifoAndDuplicatesNeverConsumeSlots() {
        var first = hold(1).subscribe();
        var second = hold(2).subscribe();
        var third = hold(3).subscribe();
        var fourth = hold(4).subscribe();
        try {
            for (long denied : List.of(1L, 3L, 5L)) {
                assertEquals("error", hold(denied).blockFirst(Duration.ofMillis(500)).type());
            }
            assertEquals(List.of(1L, 2L), started);
            second.dispose();
            assertEquals(List.of(1L, 2L, 3L), started);
            first.dispose();
            assertEquals(List.of(1L, 2L, 3L, 4L), started);
        } finally {
            first.dispose(); second.dispose(); third.dispose(); fourth.dispose();
        }
    }

    @Test
    void queuedCancellationFreesOnlyTheWaitingPlace() {
        var first = hold(1).subscribe();
        var second = hold(2).subscribe();
        hold(3).subscribe().dispose();
        var fourth = hold(4).subscribe();
        var retry = hold(3).subscribe();
        try {
            assertEquals(List.of(1L, 2L), started);
            second.dispose();
            first.dispose();
            assertEquals(List.of(1L, 2L, 4L, 3L), started);
        } finally {
            first.dispose(); second.dispose(); retry.dispose(); fourth.dispose();
        }
    }

    @Test
    void timedOutTicketNeverStartsAndItsOwnerCanRetry() {
        var admission = new ReadingAdmission(1, Duration.ofMillis(50));
        var hold = admission.run(1L, Flux::never).subscribe();
        var starts = new AtomicInteger();
        var reader = admission.run(2L, () -> {
            starts.incrementAndGet();
            return Flux.just(ReadingEvent.message("done", null));
        });
        assertEquals("error", reader.blockFirst(Duration.ofSeconds(1)).type());
        hold.dispose();
        assertEquals(0, starts.get());
        assertEquals("done", reader.blockLast(Duration.ofSeconds(1)).type());
        assertEquals(1, starts.get());
    }

    @Test
    void failureDuringConstructionAndDuringGenerationAlsoReleaseTheAccount() {
        var admission = new ReadingAdmission(1, Duration.ofSeconds(1));
        for (boolean synchronous : List.of(true, false)) {
            var attempt = admission.run(1L, () -> {
                if (synchronous) throw new IllegalStateException();
                return Flux.error(new IllegalStateException());
            });
            assertThrows(IllegalStateException.class, attempt::blockLast);
        }
        assertEquals("done", admission.run(1L,
                () -> Flux.just(ReadingEvent.message("done", null))).blockLast().type());
    }
}

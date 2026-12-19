package com.tongji.llm.rag;

import com.tongji.llm.observe.AiTrace;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/** Per-instance, bounded FIFO. No request thread, article bytes or model connection held while waiting. */
final class ReadingAdmission {
    private final int capacity;
    private final Duration patience;
    private final ArrayDeque<Ticket> waiting = new ArrayDeque<>();
    private final Set<Long> owners = new HashSet<>();
    private int active;

    ReadingAdmission(int capacity, Duration patience) {
        this.capacity = capacity;
        this.patience = patience;
    }

    private record Ticket(Long owner, Sinks.Empty<Void> ready) {}

    Flux<ReadingEvent> run(Long owner, Supplier<Flux<ReadingEvent>> work) {
        return Flux.deferContextual(context -> {
            var trace = AiTrace.from(context);
            long start = System.nanoTime();
            return Flux.using(() -> enter(owner), ticket -> {
                if (ticket.ready() == null) {
                    trace.elapsed("queue", start);
                    trace.outcome("busy", "admission");
                    return busy();
                }
                return AiTrace.timed("queue", ticket.ready().asMono().thenReturn(true)
                        .timeout(patience, Mono.just(false)))
                        .flatMapMany(admitted -> {
                            if (!admitted) trace.outcome("busy", "queue_timeout");
                            return admitted ? work.get() : busy();
                        });
            }, this::leave);
        });
    }

    private static Flux<ReadingEvent> busy() {
        return Flux.just(ReadingEvent.message("error", "同时提问的人较多，请稍后再试。"));
    }

    private synchronized Ticket enter(Long owner) {
        if (active == capacity && (owner == null || waiting.size() == capacity)) return new Ticket(null, null);
        if (owner != null && !owners.add(owner)) return new Ticket(null, null);
        var ticket = new Ticket(owner, Sinks.empty());
        if (active == capacity) {
            waiting.addLast(ticket);
        } else {
            active++;
            ticket.ready().tryEmitEmpty(); // not subscribed yet
        }
        return ticket;
    }

    private void leave(Ticket ticket) {
        if (ticket.ready() == null) return;
        Ticket next;
        synchronized (this) {
            if (ticket.owner() != null) owners.remove(ticket.owner());
            if (waiting.remove(ticket)) return; // cancelled or timed out before promotion
            next = waiting.pollFirst();
            if (next == null) active--;
        }
        // Never invoke downstream code under the lock. A concurrent cancellation
        // after pollFirst releases the newly promoted place through Flux.using.
        if (next != null) next.ready().tryEmitEmpty();
    }
}

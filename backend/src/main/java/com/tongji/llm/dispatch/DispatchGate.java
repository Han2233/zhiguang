package com.tongji.llm.dispatch;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.llm.dispatch.AiDispatch.Busy;
import com.tongji.llm.dispatch.AiDispatch.Lane;
import com.tongji.llm.observe.AiTrace;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.function.LongSupplier;

/** Short critical sections only. No user callbacks, waiting or sink emissions under the lock. */
final class DispatchGate {
    private final ArrayList<Ticket> waiting = new ArrayList<>();
    // Shared-result subscribers keep their account and one bounded queue place, never a model seat.
    private final Set<Ticket> sharing = new HashSet<>();
    private final Set<Ticket> running = new HashSet<>();
    private final Set<Long> owners = new HashSet<>();
    private final Cache<Long, Bucket> accounts = Caffeine.newBuilder()
            .maximumSize(10000).expireAfterAccess(Duration.ofMinutes(15)).build();
    private final DispatchLimits limits;
    private final LongSupplier clock;
    private final boolean model;
    private final int capacity, queueLimit;
    private final long patience, aging;
    private final Bucket global, guest;
    private long rejected, timedOut, throttled;

    DispatchGate(DispatchLimits limits, boolean model, LongSupplier clock) {
        this.limits = limits;
        this.model = model;
        this.clock = clock;
        capacity = model ? limits.getModelCapacity() : limits.getCapacity();
        queueLimit = model ? limits.getCapacity() : limits.getQueueCapacity();
        patience = Duration.ofMillis(model ? limits.getModelWaitMs() : limits.getWaitMs()).toNanos();
        aging = Duration.ofMillis(limits.getAgingMs()).toNanos();
        global = new Bucket(limits.getGlobalBurst(), limits.getGlobalPerMinute());
        guest = new Bucket(limits.getGuestBurst(), limits.getGuestPerMinute());
    }

    private static final class Bucket {
        final int burst, perMinute;
        double tokens;
        long last;

        Bucket(int burst, int perMinute) {
            this.burst = burst;
            this.perMinute = perMinute;
            tokens = burst;
        }

        boolean available(long now) {
            tokens = Math.min(burst, tokens + Math.max(0, now - last) * (perMinute / 60_000_000_000d));
            last = now;
            return tokens >= 1;
        }
    }

    final class Ticket implements AutoCloseable {
        final Lane lane;
        final Long owner;
        final long since;
        final Sinks.Empty<Void> signal = Sinks.empty();
        boolean queued;
        boolean expired;
        private Sinks.Empty<Void> resumed;
        private long resumeTime;

        private long submitted() { return resumed == null ? since : resumeTime; }
        private Sinks.Empty<Void> startSignal() { return resumed == null ? signal : resumed; }

        boolean park() { return parkReader(this); }
        Mono<Void> resume(AiTrace trace) {
            synchronized (DispatchGate.this) {
                if (!sharing.remove(this)) return Mono.error(new java.util.concurrent.CancellationException());
                resumeTime = clock.getAsLong();
                resumed = Sinks.empty();
                queued = !eligible(lane);
                if (queued) waiting.add(this);
                else running.add(this);
            }
            return ready(trace);
        }

        Ticket(Lane lane, Long owner, long since) {
            this.lane = lane;
            this.owner = owner;
            this.since = since;
        }

        Mono<Void> ready(AiTrace trace) {
            long since = submitted();
            String stage = model ? "model_queue" : lane == Lane.PUBLIC ? "dispatch_queue" : "queue";
            if (!queued) {
                trace.elapsed(stage, since);
                return Mono.empty();
            }
            long remaining = patience - (clock.getAsLong() - since);
            Mono<Void> pending = remaining <= 0 ? Mono.error(expire(this))
                    : startSignal().asMono().timeout(Duration.ofNanos(remaining), Mono.defer(() -> Mono.error(expire(this))));
            var once = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable stop = () -> {
                if (once.compareAndSet(false, true)) trace.elapsed(stage, since);
            };
            return pending.doOnSuccess(ignored -> stop.run()).doOnError(ignored -> stop.run()).doOnCancel(stop);
        }

        @Override public void close() { release(this); }
    }

    private Busy reject(String reason) {
        rejected++;
        if (reason.equals("rate_limit") || reason.equals("global_limit")) throttled++;
        return new Busy(reason);
    }

    private synchronized Busy expire(Ticket ticket) {
        if (!ticket.expired) {
            ticket.expired = true;
            timedOut++;
        }
        return new Busy(model ? "model_queue_timeout" : "queue_timeout");
    }

    synchronized Ticket enter(Lane lane, Long owner) {
        long now = clock.getAsLong();
        boolean anonymous = !model && owner == null && lane != Lane.PUBLIC;
        if (!model && owner != null && owners.contains(owner)) throw reject("account_busy");
        if (anonymous && running.stream().anyMatch(t -> t.owner == null && t.lane != Lane.PUBLIC))
            throw reject("guest_busy");

        boolean immediate = eligible(lane);
        if (!immediate) {
            if (anonymous) throw reject("guest_busy");
            if (waiting.size() + sharing.size() >= queueLimit) throw reject("queue_full");
            if (!model && lane.priority > 0 && queueLimit > 2 &&
                    waiting.stream().filter(t -> t.lane.priority > 0).count() >= queueLimit - 2)
                throw reject("queue_full");
        }
        if (!model) {
            Bucket account = owner != null
                    ? accounts.get(owner, key -> new Bucket(limits.getAccountBurst(), limits.getAccountPerMinute()))
                    : anonymous ? guest : null;
            if (account != null && !account.available(now)) throw reject("rate_limit");
            if (!global.available(now)) throw reject("global_limit");
            if (account != null) account.tokens--;
            global.tokens--;
            if (owner != null) owners.add(owner);
        }
        Ticket ticket = new Ticket(lane, owner, now);
        if (immediate) running.add(ticket);
        else {
            ticket.queued = true;
            waiting.add(ticket);
        }
        return ticket;
    }

    private int seatsIn(AiDispatch.Pool pool) {
        int group = 0;
        for (Ticket ticket : running) {
            if (ticket.lane.pool == pool) group++;
        }
        return group;
    }

    private boolean eligible(Lane lane) {
        if (running.size() >= capacity) return false;
        int lower = 0;
        for (Ticket ticket : running) {
            if (ticket.lane.priority > 0) lower++;
        }
        // Keep an interactive seat even when batch work fills all its own pools.
        if (lane.priority > 0 && capacity > 1 && lower >= capacity - 1) return false;
        int group = seatsIn(lane.pool);
        if (model) return lane != Lane.READER || group < lane.pool.limit;
        if (group < lane.pool.limit) return true;
        if (lane == Lane.READER) {
            return group < capacity - 1 && group < lane.pool.limit + limits.getReaderExtraSlots();
        }
        // At most one extra search operation, with at least one global seat left after admission.
        return lane.pool == AiDispatch.Pool.SEARCH && group == lane.pool.limit
                && running.size() < capacity - 1;
    }

    private boolean needsBorrowedSeat(Lane lane) {
        return !model && seatsIn(lane.pool) >= lane.pool.limit;
    }

    private boolean parkReader(Ticket ticket) {
        var admitted = new ArrayList<Ticket>();
        synchronized (this) {
            if (model || ticket.owner == null || ticket.lane != Lane.READER || !running.remove(ticket)) return false;
            // A full queue can still trade one ready waiter for a parked follower under this lock.
            // If no waiter can use the seat, keep the original ticket without exceeding the queue bound.
            promote(admitted);
            if (waiting.size() + sharing.size() >= queueLimit) {
                running.add(ticket);
                return false;
            }
            sharing.add(ticket);
        }
        for (Ticket next : admitted) next.startSignal().tryEmitEmpty();
        return true;
    }

    private void release(Ticket ticket) {
        var admitted = new ArrayList<Ticket>();
        synchronized (this) {
            boolean occupied = running.remove(ticket);
            if (!occupied && !waiting.remove(ticket) && !sharing.remove(ticket)) return;
            if (!model && ticket.owner != null) owners.remove(ticket.owner);
            if (!occupied) return;
            promote(admitted);
        }
        for (Ticket next : admitted) next.startSignal().tryEmitEmpty();
    }

    private void promote(ArrayList<Ticket> admitted) {
        long now = clock.getAsLong();
        // Replacing a background job with an interactive job may also free a reserved seat.
        while (!waiting.isEmpty() && running.size() < capacity) {
            Ticket next = nextEligible(now);
            if (next == null) break;
            waiting.remove(next);
            running.add(next);
            admitted.add(next);
        }
    }

    private Ticket nextEligible(long now) {
        Ticket next = null;
        boolean borrowed = false;
        long best = Long.MIN_VALUE;
        for (Ticket candidate : waiting) {
            long waited = now - candidate.submitted();
            if (candidate.expired || waited >= patience || !eligible(candidate.lane)) continue;
            // An earlier arrival overtakes a newer, higher-priority job after a bounded head start.
            long rank = waited - candidate.lane.priority * aging;
            // A pool may borrow only after eligible requests with ordinary seats.
            boolean candidateBorrows = needsBorrowedSeat(candidate.lane);
            if (next != null && candidateBorrows != borrowed) {
                if (candidateBorrows) continue;
            } else if (rank <= best) continue;
            next = candidate;
            borrowed = candidateBorrows;
            best = rank;
        }
        return next;
    }

    record Stats(int running, int capacity, int waiting, int queueLimit, long rejected, long timedOut, long throttled) {}

    synchronized Stats stats() {
        return new Stats(running.size(), capacity, waiting.size() + sharing.size(), queueLimit, rejected, timedOut, throttled);
    }
}

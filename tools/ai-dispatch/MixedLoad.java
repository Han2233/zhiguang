import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.dispatch.AiDispatch.Lane;
import com.tongji.llm.dispatch.DispatchLimits;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Fixed open-loop arrivals and simulated service times. Uses the production operation and model gates. */
public final class MixedLoad {
    private static final Lane[] MIX = {
            Lane.READER, Lane.READER, Lane.SEARCH, Lane.READER, Lane.OVERVIEW,
            Lane.READER, Lane.DISCUSSION, Lane.READER, Lane.WRITING, Lane.PUBLIC
    };

    record Result(Lane lane, String outcome, long queueMs, long totalMs) {}

    public static void main(String[] args) throws Exception {
        int extra = Integer.parseInt(args[0]);
        int minutes = Integer.parseInt(args[1]);
        int repetition = Integer.parseInt(args[2]);
        if (extra < 0 || extra > 2 || minutes < 1 || minutes > 10 || repetition < 0 || repetition > 100)
            throw new IllegalArgumentException("invalid load parameters");
        for (int users : new int[]{12, 30, 60}) run(extra, repetition, "burst-" + users, users, 0);
        run(extra, repetition, "steady-1/s", minutes * 12, 1000);
        run(extra, repetition, "steady-3/s", minutes * 36, 333);
        run(extra, repetition, "steady-6/s", minutes * 216, 167);
    }

    private static void run(int extra, int repetition, String label, int count, int interval) throws Exception {
        var limits = new DispatchLimits();
        limits.setReaderExtraSlots(extra);
        var dispatch = new AiDispatch(limits);
        var jobs = new ArrayList<CompletableFuture<Result>>(count);
        try (var arrivals = Executors.newScheduledThreadPool(1)) {
            long epoch = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            for (int i = 0; i < count; i++) {
                int seq = i;
                var job = new CompletableFuture<Result>();
                jobs.add(job);
                long planned = epoch + TimeUnit.MILLISECONDS.toNanos((long) seq * interval);
                arrivals.schedule(() -> {
                    Lane lane = MIX[(seq + repetition) % MIX.length];
                    schedule(dispatch, lane, seq, repetition, planned).subscribe(job::complete, job::completeExceptionally);
                }, Math.max(0, planned - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
            CompletableFuture.allOf(jobs.toArray(CompletableFuture<?>[]::new))
                    .get((long) count * interval / 1000 + 30, TimeUnit.SECONDS);
        }
        List<Result> rows = jobs.stream().map(CompletableFuture::join).toList();
        print(extra, repetition, label, "ALL", rows);
        for (Lane lane : Lane.values()) print(extra, repetition, label, lane.name(),
                rows.stream().filter(r -> r.lane == lane).toList());
        assertIdle(dispatch);
        var cancellationDispatch = new AiDispatch(limits);
        var cancelled = cancellationDispatch.stream(Lane.READER, Long.MAX_VALUE, false,
                () -> Flux.concat(Flux.just(true), Mono.never())).take(1).blockLast(Duration.ofSeconds(2));
        if (!Boolean.TRUE.equals(cancelled)) throw new AssertionError("cancel fixture failed");
        assertIdle(cancellationDispatch);
    }

    private static Mono<Result> schedule(AiDispatch dispatch, Lane lane, int seq, int repetition, long planned) {
        var started = new AtomicLong(-1);
        int jitter = Math.floorMod(seq * 199 + repetition * 127, 420);
        int retrieval = lane == Lane.OVERVIEW ? 480 : 90;
        int modelMs = switch (lane) {
            case READER -> seq % 9 == 0 ? 2800 : 760;
            case SEARCH -> 1500;
            case OVERVIEW -> 2800;
            case DISCUSSION, WRITING, PUBLIC -> 1050;
        };
        return dispatch.stream(lane, (long) seq + 1, false, () -> {
            started.set(msSince(planned));
            return Mono.delay(Duration.ofMillis(retrieval))
                    .thenMany(Flux.deferContextual(context -> AiDispatch.model(context,
                            () -> Mono.delay(Duration.ofMillis(modelMs + jitter)).thenReturn(true).flux())));
        }).then(Mono.fromSupplier(() -> new Result(lane, "completed", started.get(), msSince(planned))))
                .onErrorResume(AiDispatch.Busy.class, error ->
                        Mono.just(new Result(lane, error.reason(), started.get(), msSince(planned))));
    }

    private static long msSince(long nanoTime) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanoTime);
    }

    private static void print(int extra, int repetition, String label, String lane, List<Result> rows) {
        var counts = new TreeMap<String, Long>();
        for (Result row : rows) counts.merge(row.outcome, 1L, Long::sum);
        long queueP95 = p95(rows.stream().filter(r -> r.queueMs >= 0).map(Result::queueMs).toList());
        long completionP95 = p95(rows.stream().filter(r -> r.outcome.equals("completed")).map(Result::totalMs).toList());
        System.out.printf(Locale.ROOT, "extra=%d repeat=%d scenario=%s lane=%s sent=%d admitted_queue_p95_ms=%d completion_p95_ms=%d outcomes=%s%n",
                extra, repetition, label, lane, rows.size(), queueP95, completionP95, counts);
    }

    private static long p95(List<Long> samples) {
        if (samples.isEmpty()) return -1;
        var sorted = samples.stream().sorted().toList();
        return sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
    }

    private static void assertIdle(AiDispatch dispatch) {
        var snapshot = dispatch.snapshot();
        if (snapshot.running() != 0 || snapshot.waiting() != 0 || snapshot.models() != 0 || snapshot.modelWaiting() != 0)
            throw new AssertionError("dispatcher not idle: " + snapshot);
    }
}

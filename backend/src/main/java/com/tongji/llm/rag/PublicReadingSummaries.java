package com.tongji.llm.rag;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.observe.AiTrace;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Only the two public article digests. Never multicast the model stream or store a chat transcript. */
final class PublicReadingSummaries {
    private static final int FORMAT = 1;
    private final Cache<Key, List<ReadingEvent>> completed = Caffeine.newBuilder()
            .maximumSize(128).expireAfterWrite(Duration.ofMinutes(5)).build();
    // Guard registration and publication together. No I/O, subscription or callback under this lock.
    private final Map<Key, Sinks.One<List<ReadingEvent>>> running = new HashMap<>();

    record Key(String version, String sha, String model, boolean longArticle, boolean review, int format) {}

    static Key key(String version, String sha, String model, boolean longArticle, boolean review, String question) {
        String preset = longArticle ? "请概括这篇文章的核心内容，保留重要条件和结尾的补充。" : "这篇文章的要点是什么？";
        if (!preset.equals(question)) return null;
        return new Key(version, sha, model, longArticle, review, FORMAT);
    }

    Flux<ReadingEvent> read(Key key, AiTrace trace, Runnable verify, Supplier<Flux<ReadingEvent>> generate) {
        return Flux.defer(() -> {
            List<ReadingEvent> hit;
            Sinks.One<List<ReadingEvent>> flight;
            boolean leader;
            synchronized (running) {
                hit = completed.getIfPresent(key);
                leader = hit == null && !running.containsKey(key);
                flight = hit == null ? running.computeIfAbsent(key, ignored -> Sinks.one()) : null;
            }
            if (hit != null) {
                trace.cache("summary_hit");
                return replay(hit, verify);
            }
            if (leader) {
                trace.cache("summary_miss");
                var digest = new Digest();
                // The generator checks the source one last time before onComplete.
                return Flux.defer(generate).doOnNext(digest::add)
                        .doOnComplete(() -> {
                            var result = digest.finish(trace);
                            // Only cancellation elects a replacement. A bad generation must not
                            // turn every joined reader into a separate model retry.
                            publish(key, flight, result, digest.persistable, result == null
                                    ? new IllegalStateException("No verifiable citation") : null);
                        })
                        .doOnError(error -> publish(key, flight, null, false, error))
                        .doOnCancel(() -> publish(key, flight, null, false, null));
            }
            trace.cache("summary_join");
            long start = System.nanoTime();
            return AiDispatch.waitForSummary(flight.asMono()
                            .doOnTerminate(() -> trace.elapsed("cache_wait", start))
                            .doOnCancel(() -> trace.elapsed("cache_wait", start)))
                    .flatMapMany(events -> replay(events, verify))
                    // A disconnected leader cannot cancel the other readers. Elect one replacement
                    // using its own verified source, dispatcher ticket, generator and trace.
                    .switchIfEmpty(Flux.defer(() -> {
                        verify.run();
                        return read(key, trace, verify, generate);
                    }).subscribeOn(Schedulers.boundedElastic()));
        });
    }

    private void publish(Key key, Sinks.One<List<ReadingEvent>> flight,
                         List<ReadingEvent> events, boolean persist, Throwable error) {
        synchronized (running) {
            if (!running.remove(key, flight)) return;
            if (persist && events != null) completed.put(key, events);
        }
        if (events != null) flight.tryEmitValue(events);
        else if (error != null) flight.tryEmitError(error);
        else flight.tryEmitEmpty();
    }

    private static Flux<ReadingEvent> replay(List<ReadingEvent> events, Runnable verify) {
        return Flux.fromIterable(events).concatMap(event -> Mono.fromCallable(() -> {
            verify.run();
            return event;
        }).subscribeOn(Schedulers.boundedElastic()), 1)
                .concatWith(Mono.<ReadingEvent>fromRunnable(verify).subscribeOn(Schedulers.boundedElastic()));
    }

    private static final class Digest {
        private final List<ReadingEvent> claims = new ArrayList<>(3);
        private boolean valid = true;
        private boolean persistable = true;

        void add(ReadingEvent event) {
            if ("delta".equals(event.type()) || "progress".equals(event.type())) return;
            if ("discard".equals(event.type())) {
                persistable = false;
                return;
            }
            if ("claim".equals(event.type()) && claims.size() < 3 && event.line() != null && event.endLine() != null
                    && event.quote() != null && !event.quote().isBlank() && event.text() != null && !event.text().isBlank()) {
                claims.add(event);
            } else valid = false;
        }

        // A draft can hit the output limit yet the review can still return verified claims.
        // Deliver exactly those same final claims to current readers, without retaining a partial digest.
        List<ReadingEvent> finish(AiTrace trace) {
            if (!valid || claims.isEmpty()) return null;
            persistable &= trace.reusable();
            return List.copyOf(claims);
        }
    }
}

package com.tongji.llm.rag;

import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.observe.AiTrace;
import com.tongji.llm.observe.AiPolicy;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.*;
import com.tongji.llm.rag.CommunityLibrary.Selection;
import com.tongji.llm.rag.CommunityLibrary.SourceChanged;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

@Service
@Slf4j
@RequiredArgsConstructor
class CommunityAssistant {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiDispatch dispatch;
    private final CommunityLibrary library;
    private final CommunityWriter writer;
    private final Semaphore slots = new Semaphore(2);
    private final Set<Long> asking = ConcurrentHashMap.newKeySet();
    private final Cache<String, Context> contexts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15)).maximumSize(256).build();

    @Value("${zhiguang.assistant.enabled:true}")
    private boolean enabled = true;
    @Value("${zhiguang.qa.enabled:true}")
    private boolean generation = true;

    private record Context(long owner, List<CommunitySource> dependencies, DialogueMemory history) {}
    record SavedSource(long postId, String version, String contentSha256) {}
    private static final class Expired extends RuntimeException {}
    static final class Busy extends RuntimeException {}

    boolean valid(long userId, String contextId) {
        try {
            resume(userId, contextId);
            return true;
        } catch (Expired | SourceChanged unavailable) {
            return false;
        }
    }

    Mono<String> restore(long owner, List<SavedSource> sources, List<String> questions) {
        return restore(owner, sources, questions, null);
    }

    Mono<String> restore(long owner, List<SavedSource> sources, List<String> questions, List<String> answers) {
        var history = new DialogueMemory(questions, answers);
        return Mono.defer(() -> {
            if (!enabled) return Mono.empty();
            if (dispatch != null) {
                return dispatch.stream(AiDispatch.Lane.SEARCH, owner, null,
                                () -> restoreSources(owner, sources, history).flux())
                        .singleOrEmpty().onErrorMap(AiDispatch.Busy.class, ignored -> new Busy());
            }
            // Release the shared assistant slot before publishing a new context for immediate follow-up.
            return Mono.using(() -> {
                if (!reserve(owner)) throw new Busy();
                return owner;
            }, account -> restoreSources(account, sources, history), this::release);
        });
    }

    private Mono<String> restoreSources(long owner, List<SavedSource> sources, DialogueMemory history) {
        if (sources.isEmpty()) return Mono.just(remember(owner, List.of(), history));
        var ids = sources.stream().map(SavedSource::postId).toList();
        return Mono.fromCallable(() -> {
                    var rows = library.current(ids);
                    for (int i = 0; i < rows.size(); i++) {
                        if (!rows.get(i).version().equalsIgnoreCase(sources.get(i).version())) throw new SourceChanged();
                    }
                    return rows;
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(rows -> Flux.fromIterable(rows).buffer(CommunityOverview.BATCH)
                        .concatMap(batch -> library.read(batch).flatMapMany(Flux::fromIterable), 1)
                        .index().doOnNext(item -> {
                            if (!item.getT2().pageSha().equalsIgnoreCase(
                                    sources.get(item.getT1().intValue()).contentSha256())) throw new SourceChanged();
                        }).count().flatMap(count -> Mono.fromCallable(() -> {
                            if (count != sources.size()) throw new SourceChanged();
                            library.verify(rows);
                            return remember(owner, rows, history);
                        }).subscribeOn(Schedulers.boundedElastic())))
                .onErrorResume(SourceChanged.class, failure -> Mono.empty());
    }

    private boolean reserve(long owner) {
        if (!asking.add(owner)) return false;
        if (slots.tryAcquire()) return true;
        asking.remove(owner);
        return false;
    }

    private void release(long owner) {
        slots.release();
        asking.remove(owner);
    }

    private String remember(long owner, List<CommunitySource> rows, DialogueMemory history) {
        String id = UUID.randomUUID().toString();
        contexts.put(id, new Context(owner, List.copyOf(rows), history));
        return id;
    }

    private Context resume(long userId, String contextId) {
        Context context = contexts.getIfPresent(contextId);
        if (context == null || context.owner != userId) throw new Expired();
        try {
            if (!context.dependencies.isEmpty()) library.verify(context.dependencies);
        } catch (SourceChanged changed) {
            contexts.invalidate(contextId);
            throw changed;
        }
        return context;
    }

    Flux<CommunityAnswer> answer(long owner, String question, List<Long> selection, String contextId) {
        return answer(owner, question, selection, contextId, false);
    }

    Flux<CommunityAnswer> answer(long owner, String question, List<Long> selection, String contextId, boolean streamText) {
        return run(owner, question, selection, contextId, streamText, false);
    }

    Flux<CommunityAnswer> overview(long owner, String question, List<Long> ids, boolean streamText) {
        return run(owner, question, List.copyOf(ids), null, streamText, true);
    }

    private Flux<CommunityAnswer> run(long owner, String question, List<Long> selection, String contextId,
                                       boolean streamText, boolean overview) {
        var trace = AiTrace.current();
        if (overview) trace.entry("overview");
        Flux<CommunityAnswer> result = Flux.defer(() -> {
            if (!enabled) trace.outcome("error", "disabled");
            if (!enabled) return Flux.just(new Failure("error", "UNAVAILABLE", "问知光暂时关闭。"));
            String status = contextId != null ? "正在复核上一轮的原文…" :
                    selection == null ? "正在检索站内公开知文…" : "正在核对选中的知文…";
            java.util.function.Supplier<Flux<CommunityAnswer>> work = () -> Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(Flux.defer(() -> prepare(owner, question, selection, contextId, streamText, overview, trace))
                            .subscribeOn(Schedulers.boundedElastic()))
                    .transform(trace::deadline)
                    .timeout(Duration.ofSeconds(40))
                    .onErrorResume(failure -> {
                        if (failure instanceof AiDispatch.Busy busy) return Flux.error(busy);
                        trace.failed(failure);
                        if (failure instanceof AiPolicy.Blocked blocked) {
                            return Flux.just(new Failure("error", "DEADLINE", blocked.getMessage()));
                        }
                        if (failure instanceof SourceChanged) {
                            return Flux.just(new Failure("error", "SOURCE_CHANGED", "有文章已更新或不可读，请重新选择。"));
                        }
                        if (failure instanceof Expired) {
                            return Flux.just(new Failure("error", "CONTEXT_EXPIRED", "本轮对话已失效，请重新提问。"));
                        }
                        log.warn("Community answer unavailable ({})", failure.getClass().getSimpleName());
                        return Flux.just(new Failure("error", "UNAVAILABLE", "暂时无法核对原文，请稍后重试。"));
                    });
            if (dispatch == null) {
                if (!trace.time("queue", () -> reserve(owner))) return Flux.just(new Failure("error", "BUSY", "请稍后再问。"));
                // Like the shared dispatcher, release before propagating onComplete/onError.
                // An immediate follow-up can subscribe inside that same callback.
                return Flux.using(() -> owner, ignored -> work.get(), this::release, true);
            }
            return dispatch.stream(overview ? AiDispatch.Lane.OVERVIEW : AiDispatch.Lane.SEARCH, owner,
                            new Notice("progress", "正在排队…"), work)
                    .onErrorResume(AiDispatch.Busy.class, busy -> {
                        trace.outcome("busy", busy.reason());
                        return Flux.just(new Failure("error", "BUSY", busy.getMessage()));
                    });
        });
        return trace.stream(result, event -> {
            if (event instanceof Claim claim) trace.event(event.type(), claim.text());
            if (event instanceof Notice notice) trace.event(event.type(), notice.text());
            if (event instanceof Failure failure) {
                switch (failure.code()) {
                    case "BUSY" -> { if (dispatch == null) trace.outcome("busy", "admission"); }
                    case "SOURCE_CHANGED" -> trace.outcome("error", "source_changed");
                    case "CONTEXT_EXPIRED" -> trace.outcome("error", "context_expired");
                    default -> trace.event("error", null);
                }
            }
        });
    }

    private Flux<CommunityAnswer> prepare(long owner, String question, List<Long> ids, String contextId, boolean streamText, boolean overview, AiTrace trace) {
        long start = System.nanoTime();
        Context prior = contextId == null ? null : resume(owner, contextId);
        Mono<Selection> selection;
        if (prior != null) selection = Mono.just(new Selection(prior.dependencies, false));
        else if (ids != null) selection = Mono.just(new Selection(library.current(ids), false));
        else selection = library.discover(question);
        return selection.doOnError(e -> trace.elapsed("retrieval", start)).flatMapMany(result -> {
            trace.elapsed("retrieval", start);
            var history = prior == null ? new DialogueMemory(List.of(), null) : prior.history;
            if (result.rows().isEmpty()) {
                // Only automatic discovery may start a conversation without documents.
                // An inaccessible selection or revoked context must never fall back to this path.
                if (ids == null && generation && (prior != null || AssistantDialogue.standaloneQuestion(question))) {
                    return respond(owner, question, history, List.of(), new CommunityEvidence(List.of(), List.of()), streamText, trace);
                }
                String message = result.partial() ? "有些文章暂时读不到，能读到的内容里还没找到相关原文。" : "还没找到相关知文，试试换个关键词吧。";
                return Flux.just(new Notice("insufficient", message), new Done("done", null));
            }
            if (overview || result.rows().size() > 5) {
                return summarize(owner, question, history, result.rows(), streamText, trace);
            }
            String status = result.partial() ? "部分知文暂时不可读，正在核对可用原文…" : "正在核对 " + result.rows().size() + " 篇知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(library.read(result.rows()).flatMapMany(articles -> {
                        CommunityEvidence evidence = trace.time("evidence", () -> CommunityEvidence.select(articles,
                                AssistantDialogue.retrievalQuery(question, history.relevant(question).questions())));
                        return respond(owner, question, history, result.rows(), evidence, streamText, trace);
                    }));
        });
    }

    /** Freeze the SQL snapshot and consume at most four bodies at once, even on a 100-post follow-up. */
    private Flux<CommunityAnswer> summarize(long owner, String question, DialogueMemory history,
                                             List<CommunitySource> rows, boolean streamText, AiTrace trace) {
        trace.entry("overview");
        var digests = new ArrayList<CommunityOverview.Digest>(rows.size());
        // Keep the topic and subsequent constraints, without scoring boilerplate such as the batch size.
        String query = AssistantDialogue.retrievalQuery(CommunityRanker.retrievalTopic(question),
                history.relevant(question).questions().stream().map(CommunityRanker::retrievalTopic).toList());
        return Flux.fromIterable(rows).buffer(CommunityOverview.BATCH)
                .concatMap(batch -> library.read(batch).map(articles -> {
                    if (articles.size() != batch.size()) throw new SourceChanged();
                    for (int i = 0; i < batch.size(); i++) {
                        if (!articles.get(i).row().equals(batch.get(i))) throw new SourceChanged();
                        var article = articles.get(i);
                        digests.add(trace.time("evidence", () -> CommunityOverview.extract(article, query, rows.size())));
                    }
                    return (CommunityAnswer) new Notice("progress", "已核对 " + digests.size() + "/" + rows.size() + " 篇");
                }), 1)
                .concatWith(Flux.defer(() -> {
                    if (digests.size() != rows.size()) throw new SourceChanged();
                    return respond(owner, question, history, rows, trace.time("evidence",
                            () -> CommunityOverview.combine(digests)), streamText, true, trace);
                }).subscribeOn(Schedulers.boundedElastic()));
    }

    private Flux<CommunityAnswer> respond(long owner, String question, DialogueMemory history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText, AiTrace trace) {
        return respond(owner, question, history, rows, evidence, streamText, false, trace);
    }

    private Flux<CommunityAnswer> respond(long owner, String question, DialogueMemory history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText, boolean overview, AiTrace trace) {
        if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows));
        var sources = new Sources("sources", evidence.previews());
        Flux<CommunityAnswer> claims = Flux.defer(() -> {
            if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows));
            if (!generation) return Flux.just(new Notice("insufficient", "AI 总结暂时关闭，仍可查看原文。"));
            if (rows.isEmpty() && !AssistantDialogue.standaloneQuestion(question)) {
                return Flux.just(new Notice("insufficient", "这段对话还没有关联知文。可以新开对话，选好文章再问我。"));
            }
            return writer.write(question, history.relevant(question), evidence, streamText, overview,
                    () -> { if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows)); });
        });
        // Verify all input rows immediately before each emission. Group small streaming
        // updates to avoid running a 100-row SQL query for every individual token.
        Flux<List<CommunityAnswer>> batches = overview && streamText
                ? claims.bufferTimeout(12, Duration.ofMillis(80), true)
                : claims.map(List::of);
        // Only committed text can resolve a later reference. Deltas and discarded drafts
        // must not survive a failed stream, and a new context is issued only after verify.
        var answer = new StringJoiner("\n");
        return Flux.<CommunityAnswer>just(sources)
                .concatWith(batches.concatMap(batch -> Mono.fromCallable(() -> {
                    if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows));
                    return batch;
                }).subscribeOn(Schedulers.boundedElastic()).flatMapMany(Flux::fromIterable), 1))
                .doOnNext(event -> {
                    if (event instanceof Claim claim) answer.add(claim.text());
                    if (event instanceof Notice notice && "explanation".equals(notice.type())) answer.add(notice.text());
                })
                .concatWith(Mono.fromCallable(() -> {
                    if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows));
                    return new Done("done", remember(owner, rows, history.append(question, answer.toString())));
                }).subscribeOn(Schedulers.boundedElastic()))
                // Deliver a failed decode only after the source check. Do not subscribe to remember().
                .takeUntil(Failure.class::isInstance)
                .onErrorResume(AiPolicy.Blocked.class, blocked -> {
                    if ("deadline".equals(blocked.reason())) return Flux.error(blocked);
                    // Preserve only the source list, and only if it is still public. Never save a partial answer.
                    return Mono.fromCallable(() -> {
                        if (!rows.isEmpty()) trace.run("verify", () -> library.verify(rows));
                        trace.failed(blocked);
                        return (CommunityAnswer) new Failure("error", blocked.reason().toUpperCase(java.util.Locale.ROOT),
                                blocked.getMessage());
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }
}

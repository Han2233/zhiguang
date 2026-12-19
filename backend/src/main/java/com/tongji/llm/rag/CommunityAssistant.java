package com.tongji.llm.rag;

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
        return Flux.defer(() -> {
            if (!enabled) return Flux.just(new Failure("error", "UNAVAILABLE", "问知光暂时关闭。"));
            var busy = new Failure("error", "BUSY", "请稍后再问。");
            if (!reserve(owner)) return Flux.just(busy);
            String status = contextId != null ? "正在复核上一轮的原文…" :
                    selection == null ? "正在检索站内公开知文…" : "正在核对选中的知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(Flux.defer(() -> prepare(owner, question, selection, contextId, streamText, overview))
                            .subscribeOn(Schedulers.boundedElastic()))
                    .timeout(Duration.ofSeconds(40))
                    .onErrorResume(failure -> {
                        if (failure instanceof SourceChanged) {
                            return Flux.just(new Failure("error", "SOURCE_CHANGED", "有文章已更新或不可读，请重新选择。"));
                        }
                        if (failure instanceof Expired) {
                            return Flux.just(new Failure("error", "CONTEXT_EXPIRED", "本轮对话已失效，请重新提问。"));
                        }
                        log.warn("Community answer unavailable ({})", failure.getClass().getSimpleName());
                        return Flux.just(new Failure("error", "UNAVAILABLE", "暂时无法核对原文，请稍后重试。"));
                    })
                    .doFinally(signal -> release(owner));
        });
    }

    private Flux<CommunityAnswer> prepare(long owner, String question, List<Long> ids, String contextId, boolean streamText, boolean overview) {
        Context prior = contextId == null ? null : resume(owner, contextId);
        Mono<Selection> selection;
        if (prior != null) selection = Mono.just(new Selection(prior.dependencies, false));
        else if (ids != null) selection = Mono.just(new Selection(library.current(ids), false));
        else selection = library.discover(question);
        return selection.flatMapMany(result -> {
            var history = prior == null ? new DialogueMemory(List.of(), null) : prior.history;
            if (result.rows().isEmpty()) {
                // Only automatic discovery may start a conversation without documents.
                // An inaccessible selection or revoked context must never fall back to this path.
                if (ids == null && generation && (prior != null || AssistantDialogue.standaloneQuestion(question))) {
                    return respond(owner, question, history, List.of(), new CommunityEvidence(List.of(), List.of()), streamText);
                }
                String message = result.partial() ? "有些文章暂时读不到，能读到的内容里还没找到相关原文。" : "还没找到相关知文，试试换个关键词吧。";
                return Flux.just(new Notice("insufficient", message), new Done("done", null));
            }
            if (overview || result.rows().size() > 5) {
                return summarize(owner, question, history, result.rows(), streamText);
            }
            String status = result.partial() ? "部分知文暂时不可读，正在核对可用原文…" : "正在核对 " + result.rows().size() + " 篇知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(library.read(result.rows()).flatMapMany(articles -> {
                        CommunityEvidence evidence = CommunityEvidence.select(articles,
                                AssistantDialogue.retrievalQuery(question, history.relevant(question).questions()));
                        return respond(owner, question, history, result.rows(), evidence, streamText);
                    }));
        });
    }

    /** Freeze the SQL snapshot and consume at most four bodies at once, even on a 100-post follow-up. */
    private Flux<CommunityAnswer> summarize(long owner, String question, DialogueMemory history,
                                             List<CommunitySource> rows, boolean streamText) {
        var digests = new ArrayList<CommunityOverview.Digest>(rows.size());
        // Keep the topic and subsequent constraints, without scoring boilerplate such as the batch size.
        String query = AssistantDialogue.retrievalQuery(CommunityRanker.retrievalTopic(question),
                history.relevant(question).questions().stream().map(CommunityRanker::retrievalTopic).toList());
        return Flux.fromIterable(rows).buffer(CommunityOverview.BATCH)
                .concatMap(batch -> library.read(batch).map(articles -> {
                    if (articles.size() != batch.size()) throw new SourceChanged();
                    for (int i = 0; i < batch.size(); i++) {
                        if (!articles.get(i).row().equals(batch.get(i))) throw new SourceChanged();
                        digests.add(CommunityOverview.extract(articles.get(i), query, rows.size()));
                    }
                    return (CommunityAnswer) new Notice("progress", "已核对 " + digests.size() + "/" + rows.size() + " 篇");
                }), 1)
                .concatWith(Flux.defer(() -> {
                    if (digests.size() != rows.size()) throw new SourceChanged();
                    return respond(owner, question, history, rows, CommunityOverview.combine(digests), streamText, true);
                }).subscribeOn(Schedulers.boundedElastic()));
    }

    private Flux<CommunityAnswer> respond(long owner, String question, DialogueMemory history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText) {
        return respond(owner, question, history, rows, evidence, streamText, false);
    }

    private Flux<CommunityAnswer> respond(long owner, String question, DialogueMemory history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText, boolean overview) {
        if (!rows.isEmpty()) library.verify(rows);
        var sources = new Sources("sources", evidence.previews());
        Flux<CommunityAnswer> claims = Flux.defer(() -> {
            if (!rows.isEmpty()) library.verify(rows);
            if (!generation) return Flux.just(new Notice("insufficient", "AI 总结暂时关闭，仍可查看原文。"));
            if (rows.isEmpty() && !AssistantDialogue.standaloneQuestion(question)) {
                return Flux.just(new Notice("insufficient", "这段对话还没有关联知文。可以新开对话，选好文章再问我。"));
            }
            return writer.write(question, history.relevant(question), evidence, streamText, overview,
                    () -> { if (!rows.isEmpty()) library.verify(rows); });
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
                    if (!rows.isEmpty()) library.verify(rows);
                    return batch;
                }).subscribeOn(Schedulers.boundedElastic()).flatMapMany(Flux::fromIterable), 1))
                .doOnNext(event -> {
                    if (event instanceof Claim claim) answer.add(claim.text());
                    if (event instanceof Notice notice && "explanation".equals(notice.type())) answer.add(notice.text());
                })
                .concatWith(Mono.fromCallable(() -> {
                    if (!rows.isEmpty()) library.verify(rows);
                    return new Done("done", remember(owner, rows, history.append(question, answer.toString())));
                }).subscribeOn(Schedulers.boundedElastic()))
                // Deliver a failed decode only after the source check. Do not subscribe to remember().
                .takeUntil(Failure.class::isInstance);
    }
}

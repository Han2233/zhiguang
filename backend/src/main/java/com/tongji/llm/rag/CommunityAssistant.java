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
import java.util.function.Supplier;

@Service
@Slf4j
@RequiredArgsConstructor
class CommunityAssistant {
    private final CommunityLibrary library;
    private final CommunityWriter writer;
    private final LearningCoach coach;
    private final Semaphore slots = new Semaphore(2);
    private final Set<Long> asking = ConcurrentHashMap.newKeySet();
    private final Cache<String, Context> contexts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15)).maximumSize(256).build();

    @Value("${zhiguang.assistant.enabled:true}")
    private boolean enabled = true;
    @Value("${zhiguang.qa.enabled:true}")
    private boolean generation = true;

    // Keep the initial conditions and two recent questions, never client-supplied prior answers.
    private record Context(long owner, List<CommunitySource> dependencies, List<String> questions) {}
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
        return withSlot(owner, () -> restoreSources(owner, sources, questions));
    }

    private <T> Mono<T> withSlot(long owner, Supplier<Mono<T>> action) {
        return Mono.defer(() -> {
            if (!enabled) return Mono.empty();
            // Release the shared slot before publishing a context for immediate follow-up.
            return Mono.using(() -> {
                if (!reserve(owner)) throw new Busy();
                return owner;
            }, account -> action.get(), this::release);
        });
    }

    record Plan(List<LearningTrack.Step> steps, List<String> tips, String contextId) {}

    Mono<Plan> plan(long owner, LearningTrack track, boolean advanced, int days, String goal) {
        return withSlot(owner, () -> Mono.fromCallable(() -> track.select(library.current(null), advanced, days))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(rows -> library.read(rows).flatMap(articles -> {
                    var steps = track.plan(articles, advanced, days);
                    library.verify(rows);
                    // A model may suggest how to practise, never which documents to trust.
                    Mono<List<String>> advice = generation ? coach.advise(track, advanced, days, goal, steps) : Mono.empty();
                    return advice.defaultIfEmpty(List.of()).flatMap(tips -> Mono.fromCallable(() -> {
                        library.verify(rows);
                        return new Plan(steps, tips, remember(owner, rows, List.of()));
                    }).subscribeOn(Schedulers.boundedElastic()));
                })).timeout(Duration.ofSeconds(25)));
    }

    private Mono<String> restoreSources(long owner, List<SavedSource> sources, List<String> questions) {
        List<String> history = questions.size() <= 3 ? questions : List.of(
                questions.getFirst(), questions.get(questions.size() - 2), questions.getLast());
        if (sources.isEmpty()) return Mono.just(remember(owner, List.of(), history));
        var ids = sources.stream().map(SavedSource::postId).toList();
        return Mono.fromCallable(() -> {
                    var rows = library.current(ids);
                    for (int i = 0; i < rows.size(); i++) {
                        if (!rows.get(i).version().equalsIgnoreCase(sources.get(i).version())) throw new SourceChanged();
                    }
                    return rows;
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(rows -> library.read(rows).flatMap(articles -> Mono.fromCallable(() -> {
                    for (int i = 0; i < articles.size(); i++) {
                        if (!articles.get(i).pageSha().equalsIgnoreCase(sources.get(i).contentSha256())) {
                            throw new SourceChanged();
                        }
                    }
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

    private String remember(long owner, List<CommunitySource> rows, List<String> questions) {
        String id = UUID.randomUUID().toString();
        contexts.put(id, new Context(owner, List.copyOf(rows), List.copyOf(questions)));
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
        return Flux.defer(() -> {
            if (!enabled) return Flux.just(new Failure("error", "UNAVAILABLE", "问知光暂时关闭。"));
            var busy = new Failure("error", "BUSY", "请稍后再问。");
            if (!reserve(owner)) return Flux.just(busy);
            String status = contextId != null ? "正在复核上一轮的原文…" :
                    selection == null ? "正在检索站内公开知文…" : "正在核对选中的知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(Flux.defer(() -> prepare(owner, question, selection, contextId, streamText))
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

    private Flux<CommunityAnswer> prepare(long owner, String question, List<Long> ids, String contextId, boolean streamText) {
        Context prior = contextId == null ? null : resume(owner, contextId);
        Mono<Selection> selection;
        if (prior != null) selection = Mono.just(new Selection(prior.dependencies, false));
        else if (ids != null) selection = Mono.just(new Selection(library.current(ids), false));
        else selection = library.discover(question);
        return selection.flatMapMany(result -> {
            var history = prior == null ? List.<String>of() : prior.questions;
            if (result.rows().isEmpty()) {
                // Only automatic discovery may start a conversation without documents.
                // An inaccessible selection or revoked context must never fall back to this path.
                if (ids == null && generation && (prior != null || AssistantDialogue.standaloneQuestion(question))) {
                    return respond(owner, question, history, List.of(), new CommunityEvidence(List.of(), List.of()), streamText);
                }
                String message = result.partial() ? "有些文章暂时读不到，能读到的内容里还没找到相关原文。" : "还没找到相关知文，试试换个关键词吧。";
                return Flux.just(new Notice("insufficient", message), new Done("done", null));
            }
            String status = result.partial() ? "仅检索了近期可读取的公开知文，正在核对原文…" : "正在核对 " + result.rows().size() + " 篇知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(library.read(result.rows()).flatMapMany(articles -> {
                        CommunityEvidence evidence = CommunityEvidence.select(articles,
                                AssistantDialogue.retrievalQuery(question, history));
                        return respond(owner, question, history, result.rows(), evidence, streamText);
                    }));
        });
    }

    private Flux<CommunityAnswer> respond(long owner, String question, List<String> history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText) {
        if (!rows.isEmpty()) library.verify(rows);
        var sources = new Sources("sources", evidence.previews());
        Flux<CommunityAnswer> claims = Flux.defer(() -> {
            if (!rows.isEmpty()) library.verify(rows);
            if (!generation) return Flux.just(new Notice("insufficient", "AI 总结暂时关闭，仍可查看原文。"));
            if (rows.isEmpty() && !AssistantDialogue.standaloneQuestion(question)) {
                return Flux.just(new Notice("insufficient", "这段对话还没有关联知文。可以新开对话，选好文章再问我。"));
            }
            return writer.write(question, history, evidence, streamText);
        });
        return Flux.<CommunityAnswer>just(sources)
                .concatWith(claims.concatMap(claim -> Mono.fromCallable(() -> {
                    // Include every input, even if the model only cited one of them.
                    if (!rows.isEmpty()) library.verify(rows);
                    return claim;
                }).subscribeOn(Schedulers.boundedElastic()), 1))
                .concatWith(Mono.fromCallable(() -> {
                    if (!rows.isEmpty()) library.verify(rows);
                    var questions = new ArrayList<>(history);
                    if (questions.size() == 3) questions.remove(1);
                    questions.add(question);
                    return new Done("done", remember(owner, rows, questions));
                }).subscribeOn(Schedulers.boundedElastic()));
    }
}

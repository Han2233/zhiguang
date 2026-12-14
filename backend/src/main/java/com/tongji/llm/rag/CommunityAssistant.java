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

    // Keep the initial conditions and two recent questions, never client-supplied prior answers.
    private record Context(long owner, List<CommunitySource> dependencies, List<String> questions) {}
    private static final class Expired extends RuntimeException {}

    boolean valid(long userId, String contextId) {
        try {
            resume(userId, contextId);
            return true;
        } catch (Expired | SourceChanged unavailable) {
            return false;
        }
    }

    private Context resume(long userId, String contextId) {
        Context context = contexts.getIfPresent(contextId);
        if (context == null || context.owner != userId) throw new Expired();
        try {
            library.verify(context.dependencies);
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
            if (!asking.add(owner)) return Flux.just(busy);
            if (!slots.tryAcquire()) {
                asking.remove(owner);
                return Flux.just(busy);
            }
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
                    .doFinally(signal -> {
                        slots.release();
                        asking.remove(owner);
                    });
        });
    }

    private Flux<CommunityAnswer> prepare(long owner, String question, List<Long> ids, String contextId, boolean streamText) {
        Context prior = contextId == null ? null : resume(owner, contextId);
        Mono<Selection> selection;
        if (prior != null) selection = Mono.just(new Selection(prior.dependencies, false));
        else if (ids != null) selection = Mono.just(new Selection(library.current(ids), false));
        else selection = library.discover(question);
        return selection.flatMapMany(result -> {
            if (result.rows().isEmpty()) {
                String message = result.partial() ? "部分文章未能读取，现有原文没有匹配内容。" : "没找到相关原文，试试换个关键词。";
                return Flux.just(new Notice("insufficient", message), new Done("done", null));
            }
            var history = prior == null ? List.<String>of() : prior.questions;
            String status = result.partial() ? "仅检索了近期可读取的公开知文，正在核对原文…" : "正在核对 " + result.rows().size() + " 篇知文…";
            return Flux.<CommunityAnswer>just(new Notice("progress", status))
                    .concatWith(library.read(result.rows()).flatMapMany(articles -> {
                        CommunityEvidence evidence = CommunityEvidence.select(articles, question);
                        return respond(owner, question, history, result.rows(), evidence, streamText);
                    }));
        });
    }

    private Flux<CommunityAnswer> respond(long owner, String question, List<String> history,
                                          List<CommunitySource> rows, CommunityEvidence evidence, boolean streamText) {
        library.verify(rows);
        var sources = new Sources("sources", evidence.previews());
        Flux<CommunityAnswer> claims = Flux.defer(() -> {
            library.verify(rows);
            if (!generation) return Flux.just(new Notice("insufficient", "AI 总结暂时关闭，仍可查看原文。"));
            return writer.write(question, history, evidence, streamText);
        });
        return Flux.<CommunityAnswer>just(sources)
                .concatWith(claims.concatMap(claim -> Mono.fromCallable(() -> {
                    // Include every input, even if the model only cited one of them.
                    library.verify(rows);
                    return claim;
                }).subscribeOn(Schedulers.boundedElastic()), 1))
                .concatWith(Mono.fromCallable(() -> {
                    library.verify(rows);
                    String id = UUID.randomUUID().toString();
                    var questions = new ArrayList<>(history);
                    if (questions.size() == 3) questions.remove(1);
                    questions.add(question);
                    contexts.put(id, new Context(owner, List.copyOf(rows), List.copyOf(questions)));
                    return new Done("done", id);
                }).subscribeOn(Schedulers.boundedElastic()));
    }
}

package com.tongji.comment;

import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.observe.AiObservations;
import com.tongji.llm.observe.AiTrace;
import com.tongji.llm.rag.PublicCommentAnswer;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@RequiredArgsConstructor
@Slf4j
class CommentTaskWorker {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiDispatch dispatch;
    record Queued() {}

    private final CommentTasks tasks;
    private final PublicCommentAnswer answer;
    private final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("comment-answer-", 1).factory());
    private final AtomicBoolean queued = new AtomicBoolean();

    @TransactionalEventListener
    public void submitted(Queued event) {
        wake();
    }

    // Jobs live in MySQL. The event saves latency; the sweep recovers missed events and expired leases.
    @Scheduled(fixedDelayString = "${zhiguang.comment.sweep-ms:25000}")
    public void wake() {
        if (pool.isShutdown() || !queued.compareAndSet(false, true)) return;
        pool.execute(() -> {
            queued.set(false);
            try {
                while (!pool.isShutdown()) {
                    if (dispatch == null) {
                        if (!claimAndRun()) break;
                    } else if (!tasks.hasReadyJob() || !dispatch.blocking(AiDispatch.Lane.PUBLIC, null, this::claimAndRun)) {
                        break;
                    }
                }
            } catch (AiDispatch.Busy saturated) {
                // No lease yet: leave it durable and do not consume the user's retry allowance.
                if (!pool.isShutdown()) pool.schedule(this::wake, 5, TimeUnit.SECONDS);
            } catch (RuntimeException unavailable) {
                log.warn("Comment task store unavailable ({})", unavailable.getClass().getSimpleName());
            }
        });
    }

    @Autowired(required = false)
    private AiObservations observations;

    private boolean claimAndRun() {
        CommentTasks.Job job = tasks.claim();
        if (job == null) return false;
        run(job);
        return true;
    }

    // Inference is outside the short claim / completion transactions.
    void run(CommentTasks.Job job) {
        AiTrace trace = observations == null ? AiTrace.current() :
                observations.job(job.taskId(), job.generation(), job.readyAt());
        try (var ignored = trace.bind()) {
            try {
                var result = answer.answer(job.postId(), job.question(), job.trail());
                trace.run("publish", () -> tasks.succeed(job, result));
            } catch (RuntimeException failure) {
                if (failure instanceof AiDispatch.Busy busy) trace.outcome("busy", busy.reason());
                else trace.failed(failure);
                log.warn("Comment task {} failed ({})", job.taskId(), failure.getClass().getSimpleName());
                trace.run("record_failure", () -> tasks.fail(job));
                if (!pool.isShutdown()) {
                    pool.schedule(this::wake, 5, TimeUnit.SECONDS);
                    pool.schedule(this::wake, 16, TimeUnit.SECONDS);
                }
            }
        } finally {
            trace.finish();
        }
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
    }
}

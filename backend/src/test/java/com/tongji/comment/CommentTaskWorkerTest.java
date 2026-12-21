package com.tongji.comment;

import com.tongji.comment.CommentTasks.Job;
import com.tongji.llm.rag.PublicCommentAnswer;
import com.tongji.llm.observe.AiObservations;
import com.tongji.llm.observe.AiTrace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.tongji.llm.rag.PublicCommentAnswer.Result;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class CommentTaskWorkerTest {

    @Test
    void committedQueueEventDrainsConsecutiveJobsOutsideThePublishingTransaction() throws InterruptedException {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var first = job(1L);
        var second = job(2L);
        var result = new Result("示例回复", List.of(), List.of());
        var drained = new CountDownLatch(1);
        when(tasks.claim()).thenReturn(first, second).thenAnswer(invocation -> {
            drained.countDown();
            return null;
        });
        when(answer.answer(first.postId(), first.question(), first.trail())).thenReturn(result);
        when(answer.answer(second.postId(), second.question(), second.trail())).thenReturn(result);

        try (var context = new AnnotationConfigApplicationContext()) {
            var dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:");
            context.register(TransactionConfig.class);
            context.registerBean(JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
            context.registerBean(CommentTaskWorker.class, () -> new CommentTaskWorker(tasks, answer));
            context.refresh();

            var tx = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
            tx.executeWithoutResult(status -> {
                context.publishEvent(new CommentTaskWorker.Queued());
                status.setRollbackOnly();
            });
            verifyNoInteractions(tasks);
            tx.executeWithoutResult(status -> {
                context.publishEvent(new CommentTaskWorker.Queued());
                verifyNoInteractions(tasks);
            });
            assertTrue(drained.await(5, TimeUnit.SECONDS), "worker should drain both jobs after commit");
            var order = inOrder(tasks, answer);
            order.verify(tasks).claim();
            order.verify(answer).answer(first.postId(), first.question(), first.trail());
            order.verify(tasks).succeed(first, result);
            order.verify(tasks).claim();
            order.verify(answer).answer(second.postId(), second.question(), second.trail());
            order.verify(tasks).succeed(second, result);
            order.verify(tasks).claim();
            verify(tasks, never()).fail(any());
        }
    }

    @Test
    void aSaturatedWorkerLeavesTheTaskUnclaimedUntilThereIsRoom() throws Exception {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var limits = new com.tongji.llm.dispatch.DispatchLimits();
        limits.setCapacity(1);
        var dispatcher = new com.tongji.llm.dispatch.AiDispatch(limits);
        var reader = dispatcher.stream(com.tongji.llm.dispatch.AiDispatch.Lane.READER, 1L, null,
                reactor.core.publisher.Flux::never).subscribe();
        var job = job(1L);
        when(tasks.hasReadyJob()).thenReturn(true, false);
        when(tasks.claim()).thenReturn(job);
        var reply = new Result("答案", List.of(), List.of());
        when(answer.answer(job.postId(), job.question(), job.trail())).thenReturn(reply);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(com.tongji.llm.dispatch.AiDispatch.class, () -> dispatcher);
            context.registerBean(CommentTaskWorker.class, () -> new CommentTaskWorker(tasks, answer));
            context.refresh();
            context.getBean(CommentTaskWorker.class).wake();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (dispatcher.snapshot().waiting() != 1 && System.nanoTime() < end) Thread.sleep(5);
            assertEquals(1, dispatcher.snapshot().waiting());
            verify(tasks, never()).claim();
            reader.dispose();
            verify(tasks, timeout(1500).times(1)).succeed(job, reply);
            verify(tasks, never()).failPermanently(job);
        } finally { reader.dispose(); }
    }

    @Test
    void modelFailureReturnsTheSameLeaseToTheTaskStoreWithoutPublishing() {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var worker = new CommentTaskWorker(tasks, answer);
        var job = job(1L);
        when(answer.answer(job.postId(), job.question(), job.trail()))
                .thenThrow(new IllegalStateException("mock model failure"));

        try {
            worker.run(job);
            verify(tasks).failPermanently(job);
            verifyNoMoreInteractions(tasks);
        } finally {
            worker.stop();
        }
    }

    @Test
    void firstConnectionFailureMayRetryButTheSecondAttemptTerminates() {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var worker = new CommentTaskWorker(tasks, answer);
        var first = job(1L);
        var second = new CommentTasks.Job(first.taskId(), first.generation() + 1, 2, first.postId(),
                first.triggerId(), first.rootId(), first.question(), first.parent(), first.root(), first.trail());
        when(answer.answer(first.postId(), first.question(), first.trail()))
                .thenThrow(new IllegalStateException(new java.net.ConnectException("mock connection failure")));

        try {
            worker.run(first);
            worker.run(second);
            verify(tasks).fail(first);
            verify(tasks).failPermanently(second);
            verifyNoMoreInteractions(tasks);
        } finally {
            worker.stop();
        }
    }

    @Test
    void workerRecordsBothLeasesAndClearsTheThreadAfterFailure() {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var meters = new SimpleMeterRegistry();
        var job = job(7);
        when(answer.answer(job.postId(), job.question(), job.trail())).thenAnswer(invocation -> {
            assertTrue(AiTrace.current().enabled());
            throw new IllegalStateException("mock model failure");
        }).thenReturn(new Result("示例回复", List.of(), List.of()));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AiObservations.class, () -> new AiObservations(meters, true, java.util.Set.of()));
            context.registerBean(CommentTaskWorker.class, () -> new CommentTaskWorker(tasks, answer));
            context.refresh();
            var worker = context.getBean(CommentTaskWorker.class);
            worker.run(job);
            assertFalse(AiTrace.current().enabled());
            var nextLease = new Job(job.taskId(), 2, 2, job.postId(), job.triggerId(), job.rootId(),
                    job.question(), job.parent(), job.root(), job.trail());
            worker.run(nextLease);
            assertFalse(AiTrace.current().enabled());
            for (String outcome : List.of("success", "error")) {
                assertEquals(1L, meters.get("zhiguang.ai.requests")
                        .tags("entry", "public_comment", "outcome", outcome).timer().count());
            }
            verify(tasks).failPermanently(job);
            verify(tasks).succeed(eq(nextLease), any());
        }
    }

    private static Job job(long id) {
        return new Job(id, 1, 1, 388302262587494400L, id, id, "问题 " + id, "被回复评论", "根楼", List.of(new ReplyTrail.Turn("reader", "被回复评论")));
    }

    @EnableTransactionManagement(proxyTargetClass = true)
    static class TransactionConfig {}
}

package com.tongji.comment;

import com.tongji.comment.CommentTasks.Job;
import com.tongji.llm.rag.PublicCommentAnswer;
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
        when(answer.answer(first.postId(), first.question(), first.parent(), first.root())).thenReturn(result);
        when(answer.answer(second.postId(), second.question(), second.parent(), second.root())).thenReturn(result);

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
            order.verify(answer).answer(first.postId(), first.question(), first.parent(), first.root());
            order.verify(tasks).succeed(first, result);
            order.verify(tasks).claim();
            order.verify(answer).answer(second.postId(), second.question(), second.parent(), second.root());
            order.verify(tasks).succeed(second, result);
            order.verify(tasks).claim();
            verify(tasks, never()).fail(any());
        }
    }

    @Test
    void modelFailureReturnsTheSameLeaseToTheTaskStoreWithoutPublishing() {
        var tasks = mock(CommentTasks.class);
        var answer = mock(PublicCommentAnswer.class);
        var worker = new CommentTaskWorker(tasks, answer);
        var job = job(1L);
        when(answer.answer(job.postId(), job.question(), job.parent(), job.root()))
                .thenThrow(new IllegalStateException("mock model failure"));

        try {
            worker.run(job);
            verify(tasks).fail(job);
            verifyNoMoreInteractions(tasks);
        } finally {
            worker.stop();
        }
    }

    private static Job job(long id) {
        return new Job(id, 1, 1, 388302262587494400L, id, id, "问题 " + id, "被回复评论", "根楼");
    }

    @EnableTransactionManagement(proxyTargetClass = true)
    static class TransactionConfig {}
}

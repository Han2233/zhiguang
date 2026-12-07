package com.tongji.relation.outbox;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.junit.jupiter.api.Timeout;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class CanalKafkaBridgeTest {
    private static final String FILTER = "zhiguang.outbox";
    private static final Message IDLE = new Message(-1, List.of());
    private final ObjectMapper json = new ObjectMapper();
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private CanalKafkaBridge bridge;

    @AfterEach
    void stop() {
        if (bridge != null) {
            bridge.stop();
        }
    }

    @Test
    void disabledBridgeNeverCreatesAConnection() {
        bridge = bridge(() -> { throw new AssertionError("Unexpected connection"); }, false, 10);
        bridge.start();
        assertFalse(bridge.isRunning());
        verifyNoInteractions(kafka);
    }

    @Test
    void retriesConnectionFailureAndRollsBackBeforePolling() {
        CanalConnector offline = mock(CanalConnector.class);
        doThrow(new IllegalStateException("offline")).when(offline).connect();
        CanalConnector healthy = mock(CanalConnector.class);
        when(healthy.getWithoutAck(10)).thenReturn(IDLE);
        var available = List.of(offline, healthy).iterator();
        bridge = bridge(available::next, true, 10);
        var health = new CanalHealthIndicator(bridge);
        assertEquals(Status.DOWN, health.health().getStatus());
        bridge.start();
        bridge.start();

        verify(healthy, timeout(3000).atLeastOnce()).getWithoutAck(10);
        var order = inOrder(offline, healthy);
        order.verify(offline).disconnect();
        order.verify(healthy).connect();
        order.verify(healthy).subscribe(FILTER);
        order.verify(healthy).rollback();
        assertTrue(bridge.isRunning());
        assertEquals(Status.UP, health.health().getStatus());
        bridge.stop();
        assertFalse(bridge.isRunning());
        assertEquals(Status.DOWN, health.health().getStatus());
        verify(healthy).disconnect();
    }

    @Test
    void kafkaFailureReplaysWholeBatchAndAckWaitsForEveryDelivery() throws Exception {
        CanalEntry.Entry row = outboxRow();
        Message batch = new Message(42, List.of(row, row));
        CanalConnector first = mock(CanalConnector.class);
        CanalConnector replay = mock(CanalConnector.class);
        when(first.getWithoutAck(10)).thenReturn(batch);
        when(replay.getWithoutAck(10)).thenReturn(batch, IDLE);
        var connections = List.of(first, replay).iterator();
        var held = new CompletableFuture<SendResult<String, String>>();
        var sent = CompletableFuture.<SendResult<String, String>>completedFuture(null);
        var sends = List.of(sent, CompletableFuture.<SendResult<String, String>>failedFuture(
                new IOException("broker unavailable")), sent, held).iterator();
        var lastSend = new CountDownLatch(1);
        when(kafka.send(eq(OutboxTopics.CANAL_OUTBOX), anyString())).thenAnswer(call -> {
            var event = json.readTree((String) call.getArgument(1));
            assertEquals("outbox", event.path("table").textValue());
            assertEquals("INSERT", event.path("type").textValue());
            assertEquals("event", event.path("data").get(0).path("payload").textValue());
            var result = sends.next();
            if (result == held) {
                lastSend.countDown();
            }
            return result;
        });
        bridge = bridge(connections::next, true, 10);
        bridge.start();

        assertTrue(lastSend.await(3, TimeUnit.SECONDS));
        verify(first).disconnect();
        verify(first, never()).ack(anyLong());
        verify(replay).rollback();
        verify(replay, never()).ack(anyLong());
        held.complete(null);
        verify(replay, timeout(3000)).ack(42);
    }

    @Test
    void stoppingWithPendingKafkaDeliveryLeavesTheBatchUnacknowledged() {
        CanalConnector active = mock(CanalConnector.class);
        when(active.getWithoutAck(10)).thenReturn(new Message(9, List.of(outboxRow())));
        var pending = new CompletableFuture<SendResult<String, String>>();
        when(kafka.send(eq(OutboxTopics.CANAL_OUTBOX), anyString())).thenReturn(pending);
        bridge = bridge(() -> active, true, 10);
        bridge.start();

        verify(kafka, timeout(3000)).send(eq(OutboxTopics.CANAL_OUTBOX), anyString());
        bridge.stop();
        pending.complete(null);
        assertFalse(bridge.isRunning());
        verify(active, never()).ack(anyLong());
        verify(active).disconnect();
        verify(active).connect();
    }

    @Test
    void realBatchesWithOnlyIgnoredEntriesAdvanceButIdlePollsDoNot() {
        CanalConnector active = mock(CanalConnector.class);
        var transactionEnd = CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.TRANSACTIONEND).build();
        when(active.getWithoutAck(10)).thenReturn(new Message(1, List.of(transactionEnd)),
                new Message(2, List.of()), IDLE);
        bridge = bridge(() -> active, true, 10);
        bridge.start();

        verify(active, timeout(3000)).ack(2);
        bridge.stop();
        verify(active).ack(1);
        verify(active, never()).ack(-1);
        verifyNoInteractions(kafka);
    }

    @Test
    void malformedRowIsNotAcknowledgedOrSkippedToNextBatch() {
        var badRow = CanalEntry.Entry.newBuilder().setEntryType(CanalEntry.EntryType.ROWDATA)
                .setStoreValue(ByteString.copyFrom(new byte[]{(byte) 0xff})).build();
        CanalConnector failed = mock(CanalConnector.class);
        CanalConnector next = mock(CanalConnector.class);
        when(failed.getWithoutAck(10)).thenReturn(new Message(13, List.of(badRow)));
        when(next.getWithoutAck(10)).thenReturn(IDLE);
        var connections = List.of(failed, next).iterator();
        bridge = bridge(connections::next, true, 10);
        bridge.start();

        verify(next, timeout(3000)).rollback();
        verify(failed).getWithoutAck(10);
        verify(failed, never()).ack(anyLong());
        verifyNoInteractions(kafka);
    }

    @Test
    void stopInterruptsRetryAndExplicitStartCreatesAFreshSession() {
        CanalConnector offline = mock(CanalConnector.class);
        CanalConnector next = mock(CanalConnector.class);
        doThrow(new IllegalStateException("offline")).when(offline).connect();
        when(next.getWithoutAck(10)).thenReturn(IDLE);
        var connections = List.of(offline, next).iterator();
        bridge = bridge(connections::next, true, TimeUnit.MINUTES.toMillis(1));
        bridge.start();
        verify(offline, timeout(3000)).disconnect();
        bridge.stop();

        assertFalse(bridge.isRunning());
        verifyNoInteractions(next);
        bridge.start();
        verify(next, timeout(3000)).rollback();
    }

    private CanalKafkaBridge bridge(Supplier<CanalConnector> connections, boolean enabled, long retryMs) {
        return new CanalKafkaBridge(kafka, json, connections, enabled, FILTER, 10, 100, retryMs);
    }

    private static CanalEntry.Entry outboxRow() {
        var change = CanalEntry.RowChange.newBuilder()
                .setEventType(CanalEntry.EventType.INSERT)
                .addRowDatas(CanalEntry.RowData.newBuilder().addAfterColumns(
                        CanalEntry.Column.newBuilder().setName("payload").setValue("event")))
                .build();
        return CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder().setTableName("outbox"))
                .setStoreValue(change.toByteString())
                .build();
    }
}

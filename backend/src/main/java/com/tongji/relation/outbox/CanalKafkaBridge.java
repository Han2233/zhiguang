package com.tongji.relation.outbox;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.client.CanalConnectors;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/** Forwards outbox changes from Canal to Kafka with at-least-once delivery. */
@Service
public class CanalKafkaBridge implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(CanalKafkaBridge.class);

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper objectMapper;
    private final Supplier<CanalConnector> connectors;
    private final boolean enabled;
    private final String filter;
    private final int batchSize;
    private final long intervalMs;
    private final long retryIntervalMs;
    private volatile Thread worker;
    private volatile boolean stopRequested;
    private volatile boolean connected;

    @Autowired
    public CanalKafkaBridge(KafkaTemplate<String, String> kafka,
                            ObjectMapper objectMapper,
                            @Value("${canal.enabled}") boolean enabled,
                            @Value("${canal.host}") String host,
                            @Value("${canal.port}") int port,
                            @Value("${canal.destination}") String destination,
                            @Value("${canal.username}") String username,
                            @Value("${canal.password}") String password,
                            @Value("${canal.filter}") String filter,
                            @Value("${canal.batchSize}") int batchSize,
                            @Value("${canal.intervalMs}") long intervalMs,
                            @Value("${canal.retryIntervalMs:5000}") long retryIntervalMs) {
        this(kafka, objectMapper, () -> CanalConnectors.newSingleConnector(
                new InetSocketAddress(host, port), destination, username, password),
                enabled, filter, batchSize, intervalMs, retryIntervalMs);
    }

    CanalKafkaBridge(KafkaTemplate<String, String> kafka, ObjectMapper objectMapper,
                     Supplier<CanalConnector> connectors, boolean enabled, String filter,
                     int batchSize, long intervalMs, long retryIntervalMs) {
        this.kafka = kafka;
        this.objectMapper = objectMapper;
        this.connectors = connectors;
        this.enabled = enabled;
        this.filter = filter;
        this.batchSize = batchSize;
        this.intervalMs = intervalMs;
        this.retryIntervalMs = Math.max(1, retryIntervalMs);
    }

    @Override
    public synchronized void start() {
        if (!enabled || isRunning()) {
            return;
        }
        stopRequested = false;
        worker = Thread.ofPlatform().daemon().name("canal-outbox-bridge").start(this::run);
    }

    private void run() {
        try {
            while (!stopRequested) {
                try {
                    consume(connectors.get());
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    if (!stopRequested) {
                        log.warn("Canal bridge will reconnect in {} ms", retryIntervalMs, e);
                        Thread.sleep(retryIntervalMs);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void consume(CanalConnector connector) throws IOException, InterruptedException, ExecutionException {
        try {
            connector.connect();
            connector.subscribe(filter);
            connector.rollback();
            connected = true;
            log.info("Canal connected and subscribed");
            while (!stopRequested) {
                Message message = connector.getWithoutAck(batchSize);
                if (message.getId() == -1) {
                    Thread.sleep(intervalMs);
                    continue;
                }
                List<CompletableFuture<?>> deliveries = new ArrayList<>();
                for (CanalEntry.Entry entry : message.getEntries()) {
                    if (stopRequested) {
                        return;
                    }
                    if (entry.getEntryType() != CanalEntry.EntryType.ROWDATA) {
                        continue;
                    }
                    CanalEntry.RowChange change = CanalEntry.RowChange.parseFrom(entry.getStoreValue());
                    if (change.getEventType() == CanalEntry.EventType.INSERT
                            || change.getEventType() == CanalEntry.EventType.UPDATE) {
                        deliveries.add(kafka.send(OutboxTopics.CANAL_OUTBOX, toJson(entry, change)));
                    }
                }
                // A Kafka failure leaves the whole Canal batch available for replay on reconnect.
                CompletableFuture.allOf(deliveries.toArray(CompletableFuture<?>[]::new)).get();
                if (!stopRequested) {
                    connector.ack(message.getId());
                }
            }
        } finally {
            connected = false;
            try {
                connector.disconnect();
            } catch (RuntimeException e) {
                log.warn("Could not disconnect Canal connector", e);
            }
        }
    }

    private String toJson(CanalEntry.Entry entry, CanalEntry.RowChange change) throws JsonProcessingException {
        ArrayNode rows = objectMapper.createArrayNode();
        for (CanalEntry.RowData data : change.getRowDatasList()) {
            ObjectNode row = rows.addObject();
            for (CanalEntry.Column column : data.getAfterColumnsList()) {
                if ("payload".equalsIgnoreCase(column.getName())) {
                    row.put("payload", column.getValue());
                }
            }
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("table", entry.getHeader().getTableName());
        message.put("type", change.getEventType().name());
        message.set("data", rows);
        return objectMapper.writeValueAsString(message);
    }

    @Override
    public synchronized void stop() {
        stopRequested = true;
        if (isRunning()) {
            worker.interrupt();
            if (worker == Thread.currentThread()) {
                return;
            }
            try {
                worker.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    boolean isConnected() {
        return connected && !stopRequested;
    }

    @Override
    public boolean isRunning() {
        Thread current = worker;
        return current != null && current.isAlive();
    }
}

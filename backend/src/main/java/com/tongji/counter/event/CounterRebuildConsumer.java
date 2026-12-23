package com.tongji.counter.event;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.schema.BitmapShard;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 一次性离线回放。只生成隔离副本，不随 Web 服务启动，也不推进线上消费组位点。 */
public final class CounterRebuildConsumer {
    static final String STATUS = "rebuild:counter:status";
    private static final String TYPE = "knowpost";
    private static final TopicPartition SOURCE = new TopicPartition(CounterTopics.EVENTS, 0);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final DefaultRedisScript<Long> BEGIN = new DefaultRedisScript<>("""
            if redis.call('DBSIZE') ~= 0 then return 0 end
            redis.call('SET', KEYS[1], ARGV[1])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('DBSIZE') ~= tonumber(ARGV[2]) then return 0 end
            redis.call('SET', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private CounterRebuildConsumer() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected Kafka client.properties and empty local Redis port");
        var config = new Properties();
        try (var input = Files.newInputStream(Path.of(args[0]))) { config.load(input); }
        var target = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(args[1]));
        target.afterPropertiesSet();
        try (var consumer = reader(config)) {
            System.out.println(rebuild(consumer, new StringRedisTemplate(target)));
        } finally {
            target.destroy();
        }
    }

    static KafkaConsumer<String, String> reader(Properties config) {
        config.remove("group.id");
        config.remove("group.instance.id");
        config.setProperty("enable.auto.commit", "false");
        config.setProperty("allow.auto.create.topics", "false");
        config.setProperty("auto.offset.reset", "none");
        config.setProperty("isolation.level", "read_committed");
        return new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer());
    }

    static String rebuild(Consumer<String, String> kafka, StringRedisTemplate target) throws IOException {
        long end = boundary(kafka);
        kafka.assign(List.of(SOURCE));
        kafka.seek(SOURCE, 0);
        String token = "BUILDING " + UUID.randomUUID();
        if (!Long.valueOf(1).equals(target.execute(BEGIN, List.of(STATUS), token)))
            throw new IllegalStateException("Use a new, empty recovery database");
        // Only keep touched shard names and the number of active bits, never the event history.
        Map<String, Map<String, Set<String>>> posts = new HashMap<>();
        long next = 0, active = 0;
        long lastRecord = System.nanoTime();
        while (next < end) {
            var batch = kafka.poll(Duration.ofSeconds(1));
            if (batch.isEmpty() && System.nanoTime() - lastRecord > Duration.ofSeconds(30).toNanos())
                throw new IllegalStateException("No progress at offset " + next);
            for (var record : batch) {
                if (record.offset() != next || next >= end)
                    throw new IllegalStateException("Missing or unexpected record at offset " + next);
                CounterEvent event = parse(record.value());
                long uid = event.getUserId();
                String bitmap = CounterKeys.bitmapKey(event.getMetric(), TYPE, event.getEntityId(), BitmapShard.chunkOf(uid));
                posts.computeIfAbsent(event.getEntityId(), ignored -> new HashMap<>())
                        .computeIfAbsent(event.getMetric(), ignored -> new HashSet<>()).add(bitmap);
                boolean desired = event.getDelta() > 0;
                boolean previous = Objects.requireNonNull(target.opsForValue().setBit(bitmap, BitmapShard.bitOf(uid), desired));
                if (previous != desired) active += desired ? 1 : -1;
                next++;
                lastRecord = System.nanoTime();
            }
        }
        long keys = 1, counted = 0;
        for (var post : posts.entrySet()) {
            var snapshot = ByteBuffer.allocate(CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE);
            for (var metric : post.getValue().entrySet()) {
                long total = 0;
                for (String shard : metric.getValue()) {
                    Long bits = target.execute((RedisCallback<Long>) c -> c.stringCommands().bitCount(shard.getBytes(UTF_8)));
                    total += Objects.requireNonNull(bits);
                    keys++;
                }
                if (total > 0xffff_ffffL) throw new IllegalStateException("Counter overflow");
                counted += total;
                snapshot.putInt(CounterSchema.NAME_TO_IDX.get(metric.getKey()) * CounterSchema.FIELD_SIZE, (int) total);
            }
            byte[] key = CounterKeys.sdsKey(TYPE, post.getKey()).getBytes(UTF_8);
            if (!Boolean.TRUE.equals(target.execute((RedisCallback<Boolean>) c -> c.stringCommands().setNX(key, snapshot.array()))))
                throw new IllegalStateException("Snapshot already exists");
            keys++;
        }
        if (active != counted || end != boundary(kafka))
            throw new IllegalStateException("Inconsistent bitmaps or changing Kafka history");
        String ready = "READY end=" + end + " posts=" + posts.size() + " active=" + active;
        if (!Long.valueOf(1).equals(target.execute(FINISH, List.of(STATUS), token, Long.toString(keys), ready)))
            throw new IllegalStateException("Recovery database changed");
        return ready;
    }

    private static long boundary(Consumer<String, String> kafka) {
        int partitions = kafka.partitionsFor(SOURCE.topic()).size();
        long start = kafka.beginningOffsets(List.of(SOURCE)).get(SOURCE);
        long end = kafka.endOffsets(List.of(SOURCE)).get(SOURCE);
        verifyRange(partitions, start, end);
        return end;
    }

    static void verifyRange(int partitions, long start, long end) {
        if (partitions != 1 || start != 0 || end <= 0)
            throw new IllegalStateException("Expected one nonempty partition with history from offset 0");
    }

    static CounterEvent parse(String message) throws IOException {
        if (message == null) throw new IllegalArgumentException("Unexpected tombstone");
        JsonNode event = JSON.readTree(message);
        String id = event.path("entityId").textValue();
        String metric = event.path("metric").textValue();
        JsonNode uid = event.path("userId"), idx = event.path("idx"), delta = event.path("delta");
        if (!TYPE.equals(event.path("entityType").textValue()) || id == null || !id.matches("[0-9]{1,20}")
                || !uid.isIntegralNumber() || !uid.canConvertToLong() || uid.longValue() <= 0
                || metric == null || !idx.isIntegralNumber() || !idx.canConvertToInt()
                || !Objects.equals(CounterSchema.NAME_TO_IDX.get(metric), idx.intValue())
                || !delta.isIntegralNumber() || !delta.canConvertToInt() || Math.abs(delta.intValue()) != 1)
            throw new IllegalArgumentException("Invalid article interaction");
        return CounterEvent.of(TYPE, id, metric, idx.intValue(), uid.longValue(), delta.intValue());
    }
}

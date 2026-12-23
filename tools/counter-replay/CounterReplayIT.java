package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.schema.BitmapShard;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.service.impl.CounterServiceImpl;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import java.nio.file.Files;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in experiment. Only the runner's disposable Redis + one-partition Kafka are accepted. */
public class CounterReplayIT {
    static final String TYPE = "knowpost", REBUILD = "counter-rebuild", LIVE = "counter-agg";
    static final String BROKER = "127.0.0.1:" + Integer.parseInt(System.getenv("REPLAY_PORT"));
    static final String OWNER = Objects.requireNonNull(System.getenv("REPLAY_RUN"));
    static final TopicPartition TP = new TopicPartition(CounterTopics.EVENTS, 0);
    static final int SHADOW = Integer.parseInt(System.getenv("REPLAY_SHADOW"));
    static final String STATUS = CounterRebuildConsumer.STATUS;
    static final int POSTS = 32, USERS = 64;
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Configuration
    @EnableKafka
    @Import(CounterAggregationConsumer.class)
    static class Listeners {
        @Bean
        ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory() {
            var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
            factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of(
                    "bootstrap.servers", BROKER, "auto.offset.reset", "latest",
                    "enable.auto.commit", false, "session.timeout.ms", 6000, "heartbeat.interval.ms", 1500),
                    new StringDeserializer(), new StringDeserializer()));
            factory.setAutoStartup(false);
            factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL);
            factory.getContainerProperties().setPollTimeout(200);
            return factory;
        }
    }

    private Admin admin;
    private StringRedisTemplate redis;
    private AnnotationConfigApplicationContext context;
    private final Map<String,Object> results = new LinkedHashMap<>(), checks = new LinkedHashMap<>();
    private final int[][] expected = new int[POSTS][2];
    private final Set<String> bitmaps = new HashSet<>();
    private int sent;

    @Test
    void collectMeasurements() throws Exception {
        run();
    }

    // This entry point runs only in the disposable child process.
    public static void main(String[] args) throws Exception {
        if (!List.of("interrupt-after-write", OWNER).equals(Arrays.asList(args))) throw new IllegalArgumentException();
        try (var shadow = new Recovery(3)) {
            shadow.replay();
        }
    }

    private static class Recovery implements AutoCloseable {
        final LettuceConnectionFactory factory;
        final StringRedisTemplate copy;
        Recovery(int db) {
            var config = new RedisStandaloneConfiguration("127.0.0.1", SHADOW);
            config.setDatabase(db);
            factory = new LettuceConnectionFactory(config);
            factory.afterPropertiesSet();
            copy = new StringRedisTemplate(factory);
        }
        String replay() throws Exception {
            return replay(copy);
        }
        String replay(StringRedisTemplate target) throws Exception {
            var client = new Properties();
            client.setProperty("bootstrap.servers", BROKER);
            client.setProperty("group.id", REBUILD);
            try (var reader = CounterRebuildConsumer.reader(client)) {
                return CounterRebuildConsumer.rebuild(reader, target);
            }
        }
        String status() { return copy.opsForValue().get(STATUS); }
        @Override public void close() { factory.destroy(); }
    }

    private void run() throws Exception {
        try (var owner = new Recovery(15)) {
            assertEquals(OWNER, owner.copy.opsForValue().get("replay:owner"));
        }
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("REPLAY_REDIS")));
        connection.afterPropertiesSet();
        try (var kafka = Admin.create(Map.of("bootstrap.servers", BROKER));
             var spring = new AnnotationConfigApplicationContext()) {
            admin = kafka;
            context = spring;
            redis = new StringRedisTemplate(connection);
            assertEquals(OWNER, redis.opsForValue().get("replay:owner"));
            assertEquals(OWNER, admin.describeCluster().clusterId().get(45, TimeUnit.SECONDS));
            admin.createTopics(List.of(new NewTopic(TP.topic(), 1, (short)1))).all().get();
            spring.registerBean(ObjectMapper.class, () -> JSON);
            spring.registerBean(StringRedisTemplate.class, () -> redis);
            spring.register(Listeners.class);
            spring.refresh();
            var factory = new DefaultKafkaProducerFactory<String, String>(Map.of("bootstrap.servers", BROKER,
                    "acks", "all", "enable.idempotence", true, "retries", 3, "max.in.flight.requests.per.connection", 1),
                    new StringSerializer(), new StringSerializer());
            try {
                experiment(new KafkaTemplate<>(factory));
            } finally {
                factory.destroy();
            }
        } finally {
            connection.destroy();
        }
    }

    private void experiment(KafkaTemplate<String,String> template) throws Exception {
        var producer = new CounterEventProducer(template, JSON);
        var actions = new CounterServiceImpl(redis, producer, ignored -> {}, null);
        results.put("revision", System.getenv("REPLAY_SHA"));
        results.put("posts", POSTS);
        results.put("users", USERS);
        results.put("checks", checks);
        int prefix = 0;
        for (int p = 0; p < POSTS; p++) {
            String id = id(p);
            for (int i = 1; i <= USERS; i++) {
                long uid = i % 2 == 0 ? i + BitmapShard.CHUNK_SIZE : i;
                bitmaps.add(CounterKeys.bitmapKey("like", TYPE, id, BitmapShard.chunkOf(uid)));
                bitmaps.add(CounterKeys.bitmapKey("fav", TYPE, id, BitmapShard.chunkOf(uid)));
                boolean keepLike = (p + i) % 3 != 0;
                boolean addFav = (p + i) % 2 == 0, keepFav = addFav && (p + i) % 5 != 0;
                assertTrue(actions.like(TYPE, id, uid));
                sent++;
                if (!keepLike) { assertTrue(actions.unlike(TYPE, id, uid)); sent++; }
                if (addFav) { assertTrue(actions.fav(TYPE, id, uid)); sent++; }
                if (addFav && !keepFav) { assertTrue(actions.unfav(TYPE, id, uid)); sent++; }
                if (keepLike) expected[p][0]++;
                if (keepFav) expected[p][1]++;
            }
            if (p == 7) prefix = sent;
        }
        template.flush();
        assertEquals(sent, end());
        int active = Arrays.stream(expected).flatMapToInt(Arrays::stream).sum();
        assertEquals(active, activeBits());
        assertTrue(actions.isLiked(TYPE, id(0), 1));
        results.put("events", sent);
        results.put("activeBeforeLoss", active);
        results.put("expectedByPost", expected);
        // Establish the normal aggregation control first, then lose the test articles' counts and flags.
        seek(LIVE, 0);
        listener(LIVE).start();
        try { awaitOffset(LIVE, sent); }
        finally { listener(LIVE).stop(); }
        context.getBean(CounterAggregationConsumer.class).flush();
        assertEquals(POSTS * 2, matchedFields("beforeLoss"));
        // The former group has already read everything. A rebuild must ignore it and leave it alone.
        seek(REBUILD, sent);
        clearSnapshots(8);
        try (var partial = new Recovery(1)) {
            partial.replay();
            check("partialLossCopy", POSTS * 2, matchedFields(partial.copy, "partial"));
            check("originalRetained", 48, matchedFields("partialSource"));
            assertThrows(IllegalStateException.class, () -> partial.replay(redis));
            assertThrows(IllegalStateException.class, partial::replay);
        }

        clearSnapshots(POSTS);
        redis.delete(bitmaps);
        assertEquals(0, activeBits());
        assertEquals(0, matchedFields("afterLoss"));
        var properties = Path.of("test-kafka.properties");
        Files.writeString(properties, "bootstrap.servers=" + BROKER + "\ngroup.id=" + REBUILD + "\n");
        CounterRebuildConsumer.main(new String[]{properties.toString(), Integer.toString(SHADOW)});
        try (var first = new Recovery(0)) {
            assertEquals("READY end=" + sent + " posts=" + POSTS + " active=" + active, first.status());
            check("emptyTarget", POSTS * 2, matchedFields(first.copy, "firstReplay"));
            assertEquals(0, matchedFields("untouchedSource"));
            var restored = new CounterServiceImpl(first.copy, producer, ignored -> {}, null);
            int correct = 0, positive = 0;
            for (int p = 0; p < POSTS; p++) for (int i = 1; i <= USERS; i++) {
                long uid = i % 2 == 0 ? i + BitmapShard.CHUNK_SIZE : i;
                boolean like = restored.isLiked(TYPE, id(p), uid), fav = restored.isFaved(TYPE, id(p), uid);
                if (like == ((p + i) % 3 != 0)) correct++;
                if (fav == ((p + i) % 2 == 0 && (p + i) % 5 != 0)) correct++;
                if (like) positive++;
                if (fav) positive++;
            }
            check("restoredUserFlags", active, positive);
            check("allUserChoices", POSTS * USERS * 2, correct);
        }
        try (var rerun = new Recovery(2)) {
            rerun.replay();
            check("secondLossSameGroup", POSTS * 2, matchedFields(rerun.copy, "restart"));
        }
        crashChild();
        try (var fresh = new Recovery(4)) {
            fresh.replay();
            check("crashThenFreshRun", POSTS * 2, matchedFields(fresh.copy, "crash"));
            check("firstLikeAfterRestart", expected[0][0], snapshot(fresh.copy, id(0))[0]);
        }

        try (var failed = new Recovery(5)) {
            // Force SETBIT to fail on the second post, after the target has passed the empty check.
            var inject = new StringRedisTemplate(failed.factory) {
                @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                    T result = super.execute(script, keys, args);
                    opsForHash().put(CounterKeys.bitmapKey("like", TYPE, id(1), 0), "fault", "wrongtype");
                    return result;
                }
            };
            assertThrows(org.springframework.dao.DataAccessException.class, () -> failed.replay(inject));
            assertTrue(failed.status().startsWith("BUILDING "));
            results.put("writeFailure", "incomplete");
            assertTrue(failed.copy.hasKey(CounterKeys.bitmapKey("like", TYPE, id(0), 0)));
            assertFalse(failed.copy.hasKey(CounterKeys.bitmapKey("like", TYPE, id(2), 0)));
        }
        try (var repaired = new Recovery(6)) {
            repaired.replay();
            check("freshRunAfterWriteFailure", POSTS * 2, matchedFields(repaired.copy, "afterFailure"));
        }

        var duplicate = CounterEvent.of(TYPE, "8002", "like", 1, 1, 1);
        producer.publish(duplicate);
        producer.publish(duplicate);
        template.flush();
        assertEquals(sent + 2, end());
        try (var repeated = new Recovery(7)) {
            repeated.replay();
            check("sameBusinessActionTwice", 1, snapshot(repeated.copy, "8002")[0]);
        }

        // Separate databases: each processor sees the new action, each copy should contain one like.
        seek(LIVE, sent + 2);
        listener(LIVE).start();
        try (var isolated = new Recovery(8)) {
            assertTrue(actions.like(TYPE, "8006", 1));
            template.flush();
            isolated.replay();
            awaitOffset(LIVE, sent + 3);
            context.getBean(CounterAggregationConsumer.class).flush();
            check("onlineAndReplay", 1, likes("8006"));
            check("stagedDuringOnline", 1, snapshot(isolated.copy, "8006")[0]);
        } finally { listener(LIVE).stop(); }
        assertEquals(sent, committed(REBUILD));
        try (var restored = new Recovery(0)) {
            // Exercise cancellation against the isolated copy after correctness checks.
            var probe = new CounterServiceImpl(restored.copy, producer, ignored -> {}, null);
            check("canUnlikeAfterFullLoss", 1, probe.unlike(TYPE, id(0), 1) ? 1 : 0);
            assertFalse(probe.isLiked(TYPE, id(0), 1));
            template.flush();
        }
        // Append after the range is frozen, independent of the speed of the reader.
        try (var moving = new Recovery(11)) {
            var append = new StringRedisTemplate(moving.factory) {
                @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                    T result = super.execute(script, keys, args);
                    producer.publish(CounterEvent.of(TYPE, "8007", "like", 1, 1, 1));
                    template.flush();
                    return result;
                }
            };
            assertThrows(IllegalStateException.class, () -> moving.replay(append));
            assertTrue(moving.status().startsWith("BUILDING "));
            results.put("movingHistory", "rejected");
        }
        template.send(TP.topic(), "{bad").get();
        try (var invalid = new Recovery(9)) {
            assertThrows(java.io.IOException.class, invalid::replay);
            assertTrue(invalid.status().startsWith("BUILDING "));
            results.put("malformedHistory", "rejected");
        }
        admin.deleteRecords(Map.of(TP, RecordsToDelete.beforeOffset(prefix))).all().get();
        results.put("removedPrefixEvents", prefix);
        try (var expired = new Recovery(10)) {
            assertThrows(IllegalStateException.class, expired::replay);
            assertNull(expired.status());
            results.put("shortHistory", "rejected");
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of(System.getenv("REPLAY_OUT")).toFile(), results);
    }

    private void crashChild() throws Exception {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path"),
                getClass().getName(), "interrupt-after-write", OWNER).inheritIO().start();
        try (var partial = new Recovery(3)) {
            String first = CounterKeys.bitmapKey("like", TYPE, id(0), 0);
            long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (!partial.copy.hasKey(first) && child.isAlive() && System.nanoTime() < expiry) Thread.sleep(5);
            assertTrue(partial.copy.hasKey(first));
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, child.exitValue());
            assertTrue(partial.status().startsWith("BUILDING "));
            results.put("killedCopy", "incomplete");
            assertThrows(IllegalStateException.class, partial::replay);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private void check(String name, long wanted, long actual) {
        checks.put(name, Map.of("expected", wanted, "observed", actual, "passed", wanted == actual));
        System.out.printf("%s %s/%s%n", name, actual, wanted);
    }

    private String id(int p) { return Integer.toString(1000 + p); }
    private String key(String id) { return CounterKeys.sdsKey(TYPE, id); }

    private void clearSnapshots(int count) {
        for (int p = 0; p < count; p++) redis.delete(key(id(p)));
    }

    private long activeBits() {
        long total = 0;
        for (var k : bitmaps) {
            Long n = redis.execute((RedisCallback<Long>) c -> c.stringCommands().bitCount(k.getBytes(UTF_8)));
            total += Objects.requireNonNull(n);
        }
        return total;
    }

    // No getCounts() here: its on-read bitmap repair would obscure a replay failure.
    private int[] snapshot(StringRedisTemplate db, String id) {
        byte[] raw = db.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(key(id).getBytes(UTF_8)));
        if (raw == null) return null;
        assertEquals(20, raw.length);
        var bytes = ByteBuffer.wrap(raw);
        return new int[]{bytes.getInt(4), bytes.getInt(8)};
    }

    private int likes(String id) {
        int[] value = snapshot(redis, id);
        return value == null ? 0 : value[0];
    }

    private int matchedFields(String label) { return matchedFields(redis, label); }

    private int matchedFields(StringRedisTemplate db, String label) {
        int[][] values = new int[POSTS][];
        int matches = 0;
        for (int p = 0; p < POSTS; p++) {
            values[p] = snapshot(db, id(p));
            if (values[p] == null) continue;
            for (int k = 0; k < 2; k++) if (values[p][k] == expected[p][k]) matches++;
        }
        results.put(label, values);
        return matches;
    }

    private MessageListenerContainer listener(String group) {
        return context.getBean(KafkaListenerEndpointRegistry.class).getListenerContainers().stream()
                .filter(l -> group.equals(l.getGroupId())).findFirst().orElseThrow();
    }

    private long end() throws Exception {
        return admin.listOffsets(Map.of(TP, OffsetSpec.latest())).all().get().get(TP).offset();
    }

    private long committed(String group) throws Exception {
        var offset = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get().get(TP);
        return offset == null ? -1 : offset.offset();
    }

    private void seek(String group, long offset) throws Exception {
        admin.alterConsumerGroupOffsets(group, Map.of(TP, new OffsetAndMetadata(offset))).all().get();
        assertEquals(offset, committed(group));
    }

    private void awaitOffset(String group, long target) throws Exception {
        long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (committed(group) < target && System.nanoTime() < expiry) Thread.sleep(100);
        assertEquals(target, committed(group), group);
    }
}

package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.schema.BitmapShard;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.service.impl.CounterServiceImpl;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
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
    static final int POSTS = 32, USERS = 64;
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Configuration
    @EnableKafka
    @Import({CounterAggregationConsumer.class, CounterRebuildConsumer.class})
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
        run(false);
    }

    // This entry point runs only in the disposable child process.
    public static void main(String[] args) throws Exception {
        if (!List.of("interrupt-after-write", OWNER).equals(Arrays.asList(args))) throw new IllegalArgumentException();
        new CounterReplayIT().run(true);
    }

    private void run(boolean interrupt) throws Exception {
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("REPLAY_REDIS")));
        connection.afterPropertiesSet();
        try (var kafka = Admin.create(Map.of("bootstrap.servers", BROKER));
             var spring = new AnnotationConfigApplicationContext()) {
            admin = kafka;
            context = spring;
            redis = interrupt ? new StringRedisTemplate(connection) {
                @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                    super.execute(script, keys, args);
                    Runtime.getRuntime().halt(73); // Child only. Redis replied, listener has not acknowledged.
                    throw new AssertionError();
                }
            } : new StringRedisTemplate(connection);
            assertEquals(OWNER, redis.opsForValue().get("replay:owner"));
            assertEquals(OWNER, admin.describeCluster().clusterId().get(45, TimeUnit.SECONDS));
            if (!interrupt) admin.createTopics(List.of(new NewTopic(TP.topic(), 1, (short)1))).all().get();
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("experiment",
                    Map.of("counter.rebuild.enabled", "true")));
            spring.registerBean(ObjectMapper.class, () -> JSON);
            spring.registerBean(StringRedisTemplate.class, () -> redis);
            spring.register(Listeners.class);
            spring.refresh();
            if (interrupt) {
                listener(REBUILD).start();
                Thread.sleep(25000);
                throw new AssertionError("Missing crash injection");
            }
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
        assertEquals(0, likes("8001"));
        clearSnapshots(POSTS);
        redis.delete(bitmaps);
        assertEquals(0, activeBits());
        assertEquals(0, matchedFields("afterLoss"));
        replayTo(sent);
        int baseline = matchedFields("firstReplay");
        check("emptyTarget", POSTS * 2, baseline);
        assertEquals(POSTS * 2, baseline, "Stop if the intact-history control fails");
        check("restoredUserFlags", active, activeBits());
        boolean unliked = actions.unlike(TYPE, id(0), 1);
        check("canUnlikeAfterFullLoss", 1, unliked ? 1 : 0);
        if (unliked) assertTrue(actions.like(TYPE, id(0), 1)); // Keep subsequent comparisons equivalent.

        clearSnapshots(POSTS);
        // A new record proves the resumed listener has actually processed the tail.
        assertTrue(actions.like(TYPE, "8001", 1));
        template.flush();
        long tail = end();
        assertEquals(sent + (unliked ? 3 : 1), tail);
        replayTo(tail);
        assertEquals(1, likes("8001"));
        check("secondLossSameGroup", POSTS * 2, matchedFields("restart"));

        clearSnapshots(POSTS);
        seek(REBUILD, 0);
        replayTo(tail);
        check("emptyTargetExplicitRewind", POSTS * 2, matchedFields("manualReset"));

        clearSnapshots(8);
        seek(REBUILD, 0);
        replayTo(tail);
        check("partialLossRewind", POSTS * 2, matchedFields("partial"));

        clearSnapshots(POSTS);
        seek(REBUILD, 0);
        crashChild();
        results.put("committedAfterCrash", committed(REBUILD));
        results.put("firstLikeBeforeRestart", likes(id(0)));
        assertEquals(0, committed(REBUILD));
        assertEquals(1, likes(id(0)));
        replayTo(tail);
        check("crashBeforeAck", POSTS * 2, matchedFields("crash"));
        check("firstLikeAfterRestart", expected[0][0], likes(id(0)));

        // Same business event twice at distinct offsets, then a wrong-type key and a valid event.
        var duplicate = CounterEvent.of(TYPE, "8002", "like", 1, 1, 1);
        producer.publish(duplicate);
        producer.publish(duplicate);
        redis.opsForHash().put(key("8003"), "fault", "wrongtype");
        assertTrue(actions.like(TYPE, "8003", 1));
        assertTrue(actions.like(TYPE, "8004", 1));
        template.flush();
        assertEquals(tail + 4, end());
        replayTo(tail + 4);
        check("sameBusinessActionTwice", 1, likes("8002"));
        assertEquals(1, likes("8004"));
        results.put("failedRecordOffset", tail + 2);
        results.put("committedAfterFailure", committed(REBUILD));
        assertEquals("wrongtype", redis.opsForHash().get(key("8003"), "fault"));
        redis.delete(key("8003"));
        assertTrue(actions.like(TYPE, "8005", 1));
        template.flush();
        replayTo(tail + 5);
        assertEquals(1, likes("8005"));
        check("failedRedisWriteAfterRestart", 1, likes("8003"));

        // Both consumer groups receive exactly one new action. Flush once after they have committed.
        seek(LIVE, tail + 5);
        listener(LIVE).start();
        listener(REBUILD).start();
        try {
            assertTrue(actions.like(TYPE, "8006", 1));
            template.flush();
            awaitOffset(REBUILD, tail + 6);
            awaitOffset(LIVE, tail + 6);
        } finally {
            listener(LIVE).stop();
            listener(REBUILD).stop();
        }
        assertEquals(1, likes("8006"));
        results.put("beforeNormalFlush", likes("8006"));
        context.getBean(CounterAggregationConsumer.class).flush();
        check("onlineAndReplay", 1, likes("8006"));

        // Simulate expired history by truncating the prefix of this temporary topic.
        clearSnapshots(POSTS);
        admin.deleteRecords(Map.of(TP, RecordsToDelete.beforeOffset(prefix))).all().get();
        admin.deleteConsumerGroupOffsets(REBUILD, Set.of(TP)).all().get();
        assertEquals(-1, committed(REBUILD));
        results.put("removedPrefixEvents", prefix);
        replayTo(tail + 6);
        check("missingPrefix", POSTS * 2, matchedFields("shortHistory"));
        JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of(System.getenv("REPLAY_OUT")).toFile(), results);
    }

    private void crashChild() throws Exception {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path"),
                getClass().getName(), "interrupt-after-write", OWNER).inheritIO().start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), "child timeout");
            assertEquals(73, child.exitValue());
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
        redis.delete(key("8001"));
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
    private int[] snapshot(String id) {
        byte[] raw = redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(key(id).getBytes(UTF_8)));
        if (raw == null) return null;
        assertEquals(20, raw.length);
        var bytes = ByteBuffer.wrap(raw);
        return new int[]{bytes.getInt(4), bytes.getInt(8)};
    }

    private int likes(String id) {
        int[] value = snapshot(id);
        return value == null ? 0 : value[0];
    }

    private int matchedFields(String label) {
        int[][] values = new int[POSTS][];
        int matches = 0;
        for (int p = 0; p < POSTS; p++) {
            values[p] = snapshot(id(p));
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

    private void replayTo(long offset) throws Exception {
        var container = listener(REBUILD);
        container.start();
        try { awaitOffset(REBUILD, offset); }
        finally { container.stop(); }
    }
}

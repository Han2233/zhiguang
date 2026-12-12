package com.tongji.counter.service.impl;

import com.tongji.counter.schema.CounterSchema;
import com.tongji.counter.schema.BitmapShard;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Random;
import com.tongji.counter.service.CounterService.ViewerActions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class FeedBatchCountersTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final RedisConnection connection = mock(RedisConnection.class);
    private final RedisStringCommands strings = mock(RedisStringCommands.class);
    private final CounterServiceImpl counters = new CounterServiceImpl(redis, null, null, null);

    @Test
    void readsUnsignedBinaryCountsInOneRoundTrip() {
        var snapshot = ByteBuffer.allocate(CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE);
        snapshot.putInt(CounterSchema.IDX_LIKE * 4, 0xfa010280);
        snapshot.putInt(CounterSchema.IDX_FAV * 4, 258);
        snapshots(List.of(snapshot.array()));
        var result = counters.getCountsBatch("knowpost", List.of("31"), List.of("like", "fav"));
        assertEquals(Map.of("like", 0xfa010280L, "fav", 258L), result.get("31"));
        verify(strings).mGet(bytes("cnt:v1:knowpost:31"));
        verify(redis).execute(any(RedisCallback.class));
        verifyNoMoreInteractions(redis);
    }

    @Test
    void missingAndCorruptSnapshotsShareOneScanAndOneBatchOfBitmapCounts() {
        snapshots(Arrays.asList(null, new byte[1], null));
        var keys = List.of("bm:like:knowpost:31:0", "bm:like:knowpost:31:1", "bm:fav:knowpost:22:1",
                "bm:fav:knowpost:22:1", "bm:like:knowpost:99:0");
        Cursor<String> cursor = mock(Cursor.class);
        doAnswer(call -> { keys.forEach(call.getArgument(0, Consumer.class)); return null; })
                .when(cursor).forEachRemaining(any());
        when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        pipeline(List.of(3L, 4L, 5L));

        var result = counters.getCountsBatch("knowpost", List.of("31", "22", "10"), List.of("like", "fav"));
        assertEquals(Map.of("like", 7L, "fav", 0L), result.get("31"));
        assertEquals(Map.of("like", 0L, "fav", 5L), result.get("22"));
        assertEquals(Map.of("like", 0L, "fav", 0L), result.get("10"));
        verify(strings, times(3)).bitCount(any());
        verify(redis).scan(any());
        verify(cursor).close();
        verify(redis).executePipelined(any(RedisCallback.class));
    }

    @Test
    void anonymousUserMakesNoCallsAndAuthenticatedFlagsUseOneRead() {
        var ids = List.of("31", "22");
        assertTrue(counters.getViewerActionsBatch("knowpost", ids, null).isEmpty());
        verifyNoInteractions(redis);
        RedisScriptingCommands scripting = mock(RedisScriptingCommands.class);
        when(connection.scriptingCommands()).thenReturn(scripting);
        when(scripting.eval(any(), eq(ReturnType.MULTI), eq(4), any(byte[][].class)))
                .thenReturn(List.of(1L, 0L, 0L, 1L));
        when(redis.execute(any(RedisCallback.class))).thenAnswer(call ->
                call.getArgument(0, RedisCallback.class).doInRedis(connection));
        assertEquals(Map.of("31", new ViewerActions(true, false), "22", new ViewerActions(false, true)),
                counters.getViewerActionsBatch("knowpost", ids, 32777L));
        verify(scripting).eval(any(), eq(ReturnType.MULTI), eq(4),
                eq(bytes("bm:like:knowpost:31:1")), eq(bytes("bm:fav:knowpost:31:1")),
                eq(bytes("bm:like:knowpost:22:1")), eq(bytes("bm:fav:knowpost:22:1")), eq(bytes("9")));
        verify(redis).execute(any(RedisCallback.class));
        verifyNoMoreInteractions(redis);
    }

    @Test
    void eachOfOneMillionUserAddressesMapsToADistinctBitAcross32Shards() {
        int addresses = 1_048_576;
        BitSet seen = new BitSet(addresses);
        for (long id = 0; id < addresses; id++) {
            long chunk = BitmapShard.chunkOf(id);
            long bit = BitmapShard.bitOf(id);
            assertTrue(chunk < 32 && bit >= 0 && bit < 32_768);
            seen.set(Math.toIntExact(chunk * 32_768 + bit));
        }
        assertEquals(addresses, seen.cardinality());
        assertEquals(32, BitmapShard.chunkOf(addresses));
        assertEquals(0, BitmapShard.bitOf(addresses));
    }

    @Test
    void decodesBothUnsignedCountersAcrossTwentyFullFeedPages() {
        Random random = new Random(20261212);
        long[] edges = {0, 127, 128, 255, 256, 0x7fffffffL, 0x80000000L, 0xffffffffL};
        for (int page = 0; page < 20; page++) {
            var ids = new ArrayList<String>();
            var bytes = new ArrayList<byte[]>();
            var expected = new java.util.LinkedHashMap<String, Map<String, Long>>();
            for (int j = 0; j < 50; j++) {
                String id = Integer.toString(page * 50 + j);
                long like = j < edges.length ? edges[j] : Integer.toUnsignedLong(random.nextInt());
                long fav = j < edges.length ? edges[edges.length - 1 - j] : Integer.toUnsignedLong(random.nextInt());
                ids.add(id);
                bytes.add(ByteBuffer.allocate(20).putInt(17).putInt((int) like).putInt((int) fav)
                        .putInt(23).putInt(42).array());
                expected.put(id, Map.of("like", like, "fav", fav));
            }
            snapshots(bytes);
            assertEquals(expected, counters.getCountsBatch("knowpost", ids, List.of("like", "fav")));
        }
        verify(redis, times(20)).execute(any(RedisCallback.class));
        verifyNoMoreInteractions(redis);
    }

    private void snapshots(List<byte[]> values) {
        when(connection.stringCommands()).thenReturn(strings);
        when(strings.mGet(any(byte[][].class))).thenReturn(values);
        when(redis.execute(any(RedisCallback.class))).thenAnswer(call ->
                call.getArgument(0, RedisCallback.class).doInRedis(connection));
    }

    private void pipeline(List<?> values) {
        when(redis.executePipelined(any(RedisCallback.class))).thenAnswer(call -> {
            call.getArgument(0, RedisCallback.class).doInRedis(connection);
            return values;
        });
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

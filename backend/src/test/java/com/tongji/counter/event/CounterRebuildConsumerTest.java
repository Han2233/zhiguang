package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.support.Acknowledgment;

import java.util.List;

import static org.mockito.Mockito.*;

class CounterRebuildConsumerTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final Acknowledgment ack = mock(Acknowledgment.class);
    private final CounterRebuildConsumer rebuild = new CounterRebuildConsumer(json, redis);

    @ParameterizedTest
    @CsvSource({"like,1,1", "like,1,-1", "fav,2,1", "fav,2,-1"})
    @SuppressWarnings("unchecked")
    void sendsEachSignedDeltaToTheCorrectSnapshotFieldBeforeAcknowledging(String metric, int index, int delta) throws Exception {
        var event = CounterEvent.of("knowpost", "17", metric, index, 31, delta);
        rebuild.onMessage(json.writeValueAsString(event), ack);
        var order = inOrder(redis, ack);
        order.verify(redis).execute(any(RedisScript.class), eq(List.of("cnt:v1:knowpost:17")),
                eq("5"), eq("4"), eq(Integer.toString(index)), eq(Integer.toString(delta)));
        order.verify(ack).acknowledge();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedSnapshotWriteDoesNotAcknowledgeTheMessage() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("fixture write unavailable"));
        rebuild.onMessage(json.writeValueAsString(CounterEvent.of("knowpost", "17", "fav", 2, 31, 1)), ack);
        verifyNoInteractions(ack);
    }
}

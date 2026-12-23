package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class CounterRebuildConsumerTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @ParameterizedTest
    @CsvSource({"like,1,1", "like,1,-1", "fav,2,1", "fav,2,-1"})
    void acceptsEventsSerializedByTheExistingProducer(String metric, int index, int delta) throws Exception {
        var event = CounterEvent.of("knowpost", "00000000000000000017", metric, index, Long.MAX_VALUE, delta);
        assertEquals(event, CounterRebuildConsumer.parse(JSON.writeValueAsString(event)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{",
            "[]",
            "{}",
            """
            {"entityType":"other","entityId":"17","metric":"like","idx":1,"userId":31,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":"123456789012345678901","metric":"like","idx":1,"userId":31,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":17,"metric":"like","idx":1,"userId":31,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"fav","idx":1,"userId":31,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"like","idx":1,"userId":9223372036854775808,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"like","idx":1,"userId":0,"delta":1}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"like","idx":1,"userId":31,"delta":"1"}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"like","idx":1,"userId":31,"delta":0}
            """,
            """
            {"entityType":"knowpost","entityId":"17","metric":"like","idx":1,"userId":31}
            """
    })
    void rejectsMalformedAndInvalidEvents(String json) {
        var failure = assertThrows(Exception.class, () -> CounterRebuildConsumer.parse(json));
        assertTrue(failure instanceof IOException || failure instanceof IllegalArgumentException);
    }

    @Test
    void acceptsAnIntactNonemptyRange() {
        assertDoesNotThrow(() -> CounterRebuildConsumer.verifyRange(1, 0, 16));
    }

    @ParameterizedTest
    @CsvSource({"0,0,16", "2,0,16", "1,5,16", "1,0,0", "1,0,-1"})
    void rejectsMissingMultipleTruncatedOrEmptyPartitions(int partitions, long start, long end) {
        assertThrows(IllegalStateException.class, () -> CounterRebuildConsumer.verifyRange(partitions, start, end));
    }
}

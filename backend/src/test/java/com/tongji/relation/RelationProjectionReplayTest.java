package com.tongji.relation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.service.UserCounterService;
import com.tongji.relation.event.RelationEvent;
import com.tongji.relation.mapper.RelationMapper;
import com.tongji.relation.outbox.CanalOutboxConsumer;
import com.tongji.relation.outbox.OutboxMapper;
import com.tongji.relation.processor.RelationEventProcessor;
import com.tongji.relation.service.impl.RelationServiceImpl;
import com.tongji.testsupport.MapperFixture;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RelationProjectionReplayTest {
    @Test
    @SuppressWarnings("unchecked")
    void duplicateFollowRequestsAndShuffledRedeliveryConvergeToTheSourceTable() throws Exception {
        try (var sql = MapperFixture.open("RelationMapper.xml", "OutboxMapper.xml");
             var ddl = sql.getConnection().createStatement()) {
            for (String table : List.of("following", "follower")) {
                ddl.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, from_user_id BIGINT NOT NULL, "
                        + "to_user_id BIGINT NOT NULL, rel_status INT NOT NULL, created_at TIMESTAMP, "
                        + "updated_at TIMESTAMP, UNIQUE(from_user_id,to_user_id))");
            }
            ddl.execute("CREATE TABLE outbox(id BIGINT PRIMARY KEY, aggregate_type VARCHAR(32), aggregate_id BIGINT,"
                    + " type VARCHAR(32),payload VARCHAR(1024), created_at TIMESTAMP)");
            var json = new ObjectMapper();
            var mapper = sql.getMapper(RelationMapper.class);
            var quota = mock(StringRedisTemplate.class);
            when(quota.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
            var service = new RelationServiceImpl(mapper, sql.getMapper(OutboxMapper.class), quota, json, null);

            for (long from = 1; from <= 32; from++) {
                for (long to = 101; to <= 108; to++) {
                    // Two create/cancel cycles per edge plus one final create on half the edges.
                    for (int cycle = 0; cycle < 2; cycle++) {
                        assertTrue(service.follow(from, to));
                        assertTrue(service.follow(from, to));
                        assertTrue(service.unfollow(from, to));
                        assertTrue(service.unfollow(from, to));
                    }
                    if (to % 2 == 0) {
                        assertTrue(service.follow(from, to));
                        assertTrue(service.follow(from, to));
                    }
                }
            }
            List<RelationEvent> original = new ArrayList<>();
            try (var rows = ddl.executeQuery("SELECT payload FROM outbox")) {
                while (rows.next()) original.add(json.readValue(rows.getString(1), RelationEvent.class));
            }
            assertEquals(1152, original.size());
            assertEquals(640, original.stream().filter(e -> e.type().equals("FollowCreated")).count());
            original.sort(Comparator.comparingLong(RelationEvent::fromUserId)
                    .thenComparingLong(RelationEvent::toUserId).thenComparing(RelationEvent::type));
            List<RelationEvent> deliveries = new ArrayList<>();
            for (int round = 0; round < 3; round++) deliveries.addAll(original);
            Collections.shuffle(deliveries, new Random(20261212));
            var processor = new RelationEventProcessor(mapper, null, mock(UserCounterService.class));
            var consumer = new CanalOutboxConsumer(json, processor);
            var acknowledgments = new AtomicInteger();
            for (int start = 0; start < deliveries.size(); start += 64) {
                var batch = deliveries.subList(start, start + 64).stream().map(e -> Map.of("payload", e)).toList();
                consumer.onMessage(json.writeValueAsString(Map.of("table","outbox","type","INSERT","data",batch)),
                        acknowledgments::incrementAndGet);
            }
            assertEquals(54, acknowledgments.get());
            for (long from = 1; from <= 32; from++) {
                assertEquals(4, mapper.countFollowingActive(from));
                for (long to = 101; to <= 108; to++) {
                    assertEquals(to % 2 == 0 ? 1 : 0, mapper.existsFollowing(from, to));
                    assertEquals(mapper.existsFollowing(from, to), mapper.activeFollower(from, to));
                }
            }
            for (long to = 101; to <= 108; to++) {
                assertEquals(to % 2 == 0 ? 32 : 0, mapper.countFollowerActive(to));
            }
        }
    }
}

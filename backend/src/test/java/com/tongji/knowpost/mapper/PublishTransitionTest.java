package com.tongji.knowpost.mapper;

import com.tongji.testsupport.MapperFixture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PublishTransitionTest {
    @Test
    void eachDraftCanBePublishedOnceAndOnlyByItsAuthor() throws Exception {
        try (var sql = MapperFixture.open("KnowPostMapper.xml");
             var stmt = sql.getConnection().createStatement()) {
            stmt.execute("CREATE TABLE know_posts(id BIGINT PRIMARY KEY, creator_id BIGINT, status VARCHAR(16),"
                    + " publish_time TIMESTAMP, update_time TIMESTAMP)");
            var mapper = sql.getMapper(KnowPostMapper.class);
            for (long id = 1; id <= 100; id++) {
                stmt.executeUpdate("INSERT INTO know_posts(id,creator_id,status) VALUES (" + id + ",5,'draft')");
                assertEquals(0, mapper.publish(id, 6L));
                assertEquals(1, mapper.publish(id, 5L));
                for (int retry = 0; retry < 10; retry++) assertEquals(0, mapper.publish(id, 5L));
            }
            try (var rows = stmt.executeQuery("SELECT count(*) FROM know_posts "
                    + "WHERE status='published' AND publish_time IS NOT NULL")) {
                assertTrue(rows.next());
                assertEquals(100, rows.getInt(1));
            }
        }
    }
}

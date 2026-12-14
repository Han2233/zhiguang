package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.common.exception.BusinessException;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.KnowPostDetailResponse;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.testsupport.MapperFixture;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowPostDetailAccessTest {
    private static final long POST = 42L;
    private static final long AUTHOR = 7L;
    private static final long READER = 9L;
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final Map<String, String> remote = new ConcurrentHashMap<>();
    private final Cache<String, KnowPostDetailResponse> local = Caffeine.newBuilder().build();
    private final CounterService counters = mock(CounterService.class);
    private final HotKeyDetector heat = mock(HotKeyDetector.class);
    private final PublicFeedRevision revisions = mock(PublicFeedRevision.class);
    private SqlSession sql;
    private KnowPostServiceImpl service;

    @BeforeEach
    void open() throws Exception {
        sql = MapperFixture.open("KnowPostMapper.xml");
        execute("CREATE TABLE users(id BIGINT PRIMARY KEY, avatar VARCHAR, nickname VARCHAR, tags_json VARCHAR)");
        execute("CREATE TABLE know_posts(id BIGINT PRIMARY KEY, creator_id BIGINT, status VARCHAR, visible VARCHAR,"
                + "title VARCHAR, description VARCHAR, tags VARCHAR, img_urls VARCHAR, content_url VARCHAR,"
                + "content_etag VARCHAR, content_sha256 VARCHAR, publish_time TIMESTAMP, is_top BOOLEAN, type VARCHAR)");
        execute("CREATE TABLE know_post_feed_versions(scope_key VARCHAR PRIMARY KEY, revision BIGINT)");
        execute("INSERT INTO users(id,nickname) VALUES(7,'作者')");
        execute("INSERT INTO know_posts(id,creator_id,status,visible,title,description,content_url) "
                + "VALUES(42,7,'published','public','标题','第一版','https://example.invalid/42')");
        execute("INSERT INTO know_post_feed_versions VALUES('source:42',1)");
        when(revisions.supportsSourceRevision()).thenReturn(true);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> remote.get(call.getArgument(0, String.class)));
        doAnswer(call -> {
            remote.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        when(counters.getCounts("knowpost", "42", List.of("like","fav"))).thenReturn(Map.of("like",8L,"fav",2L));
        when(counters.isLiked("knowpost", "42", READER)).thenReturn(true);
        when(counters.isFaved("knowpost", "42", AUTHOR)).thenReturn(true);
        service = createService(sql.getMapper(KnowPostMapper.class));
    }

    @AfterEach
    void close() {
        if (sql != null) sql.close();
    }

    @Test
    void aVisibilityRoundTripInvalidatesTheOldSourceAndPreservesFeedVersions() throws Exception {
        KnowPostMapper mapper = sql.getMapper(KnowPostMapper.class);
        KnowPostSource before = mapper.findSourceById(42L, true);
        execute("UPDATE know_posts SET visible='private' WHERE id=42");
        mapper.advanceFeedRevisions(42L, 7L);
        execute("UPDATE know_posts SET visible='public' WHERE id=42");
        mapper.advanceFeedRevisions(42L, 7L);
        KnowPostSource after = mapper.findSourceById(42L, true);
        assertTrue(after.isPublic());
        assertNotEquals(before.version(), after.version());
        assertEquals(before.revision() + 2, after.revision());
        assertEquals(2, mapper.feedRevision("public"));
        assertEquals(2, mapper.feedRevision("mine:7"));
    }

    @Test
    void privateAuthorReadsDoNotPopulateEitherCacheOrShareDataWithAnotherViewer() throws Exception {
        execute("UPDATE know_posts SET visible='private',description='私密内容' WHERE id=42");
        var own = read(AUTHOR);
        assertEquals("私密内容", own.description());
        assertTrue(own.faved());
        assertDenied(READER);
        assertDenied(null);
        execute("UPDATE know_posts SET status='draft',visible='public',description='草稿' WHERE id=42");
        assertEquals("草稿", read(AUTHOR).description());
        assertDenied(READER);
        assertDenied(null);
        verifyNoInteractions(values, heat);
        assertTrue(local.asMap().isEmpty());
    }

    @Test
    void publicLocalAndRedisHitsRefreshViewerStateAndRevocationBlocksPreviouslyWarmPages() throws Exception {
        var guest = read(null);
        assertEquals(8L, guest.likeCount());
        assertFalse(guest.liked());
        assertFalse(guest.faved());
        assertEquals(1, remote.size());
        String key = remote.keySet().iterator().next();
        when(heat.ttlForPublic(60, "knowpost:42")).thenReturn(80);
        when(redis.getExpire(key)).thenReturn(22L);

        var reader = read(READER);
        assertTrue(reader.liked());
        assertFalse(reader.faved());
        verify(redis).expire(key, Duration.ofSeconds(80));

        local.invalidateAll();
        var author = read(AUTHOR);
        assertFalse(author.liked());
        assertTrue(author.faved());
        verify(values, times(2)).get(key);
        assertEquals(1, local.asMap().size());

        execute("UPDATE know_posts SET visible='private',description='作者修改' WHERE id=42");
        clearInvocations(values, heat);
        assertDenied(null);
        assertDenied(READER);
        assertEquals("作者修改", read(AUTHOR).description());
        local.invalidateAll();
        assertDenied(null);
        execute("UPDATE know_posts SET status='deleted' WHERE id=42");
        assertDenied(AUTHOR);
        assertDenied(null);
        execute("DELETE FROM know_posts WHERE id=42");
        assertDenied(AUTHOR);
        assertEquals(1, remote.size()); // Earlier public entry is still present but unreachable.
        verifyNoInteractions(values, heat);
    }

    @Test
    void aMetadataOnlyChangeUsesTheNewCommittedVersion() throws Exception {
        assertEquals("第一版", read(null).description());
        execute("UPDATE know_posts SET description='新版摘要' WHERE id=42");
        execute("UPDATE know_post_feed_versions SET revision=revision+1 WHERE scope_key='source:42'");
        assertEquals("新版摘要", read(null).description());
        assertEquals(2, remote.size());
        assertEquals(2, local.asMap().size());
    }

    @Test
    void legacySchemaWithoutTheVersionTableReadsMetadataAndPermissionsFromSql() throws Exception {
        execute("DROP TABLE know_post_feed_versions");
        when(revisions.supportsSourceRevision()).thenReturn(false);
        assertEquals("第一版", read(null).description());
        execute("UPDATE know_posts SET description='修改过的摘要' WHERE id=42");
        assertEquals("修改过的摘要", read(null).description());
        execute("UPDATE know_posts SET visible='private' WHERE id=42");
        assertDenied(READER);
        assertEquals("修改过的摘要", read(AUTHOR).description());
        assertTrue(local.asMap().isEmpty());
        verifyNoInteractions(values, heat);
    }

    @Test
    void aFullRowThatHasJustBecomePrivateCannotEnterThePublicCache() {
        KnowPostMapper changing = mock(KnowPostMapper.class);
        when(changing.findSourceById(POST, true)).thenReturn(publicSource());
        KnowPostDetailRow row = publicRow();
        row.setVisible("private");
        when(changing.findDetailById(POST)).thenReturn(row);
        assertThrows(BusinessException.class, () -> createService(changing).getDetail(POST, null));
        assertTrue(local.asMap().isEmpty());
        assertTrue(remote.isEmpty());
        verifyNoInteractions(counters);
    }

    @Test
    void eachConcurrentReaderChecksAccessButOnlyOneLoadsThePublicDetail() throws Exception {
        KnowPostMapper mapper = mock(KnowPostMapper.class);
        var allAuthorized = new CountDownLatch(8);
        when(mapper.findSourceById(POST, true)).thenAnswer(call -> {
            allAuthorized.countDown();
            return publicSource();
        });
        when(mapper.findDetailById(POST)).thenAnswer(call -> {
            assertTrue(allAuthorized.await(5, TimeUnit.SECONDS));
            return publicRow();
        });
        var readers = createService(mapper);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<KnowPostDetailResponse>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) calls.add(pool.submit(() -> readers.getDetail(POST, null)));
            for (var call : calls) assertEquals("42", call.get(5, TimeUnit.SECONDS).id());
        }
        verify(mapper, times(8)).findSourceById(POST, true);
        verify(mapper).findDetailById(POST);
        verify(values, times(1)).get(anyString());
    }

    private KnowPostServiceImpl createService(KnowPostMapper mapper) {
        return new KnowPostServiceImpl(mapper, null, new ObjectMapper().findAndRegisterModules(), null,
                counters, null, redis, local, heat, null, null, revisions);
    }

    private void execute(String statement) throws Exception {
        try (var stmt = sql.getConnection().createStatement()) {
            stmt.execute(statement);
        }
    }

    private KnowPostDetailResponse read(Long viewer) {
        // A new HTTP request normally starts a new MyBatis local session cache.
        sql.clearCache();
        return service.getDetail(POST, viewer);
    }

    private void assertDenied(Long viewer) {
        assertThrows(BusinessException.class, () -> read(viewer));
    }

    private static KnowPostSource publicSource() {
        return new KnowPostSource(POST, AUTHOR, "published", "public", "标题", null, null, null, 1);
    }

    private static KnowPostDetailRow publicRow() {
        var row = new KnowPostDetailRow();
        row.setId(POST);
        row.setCreatorId(AUTHOR);
        row.setStatus("published");
        row.setVisible("public");
        row.setTitle("标题");
        return row;
    }
}

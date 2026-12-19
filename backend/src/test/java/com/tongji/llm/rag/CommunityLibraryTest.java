package com.tongji.llm.rag;

import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.testsupport.MapperFixture;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommunityLibraryTest {
    private final CommunityRecall recall = mock(CommunityRecall.class);
    private static final Duration DEADLINE = Duration.ofSeconds(5);
    private final ArticleBodyReader reader = mock(ArticleBodyReader.class);
    private final PublicFeedRevision revisions = mock(PublicFeedRevision.class);
    private SqlSession sql;
    private KnowPostMapper mapper;
    private CommunityLibrary library;

    @BeforeEach
    void createLibrary() throws Exception {
        sql = MapperFixture.open("KnowPostMapper.xml");
        mapper = sql.getMapper(KnowPostMapper.class);
        execute("CREATE TABLE users(id BIGINT PRIMARY KEY, nickname VARCHAR)");
        execute("CREATE TABLE know_posts(id BIGINT PRIMARY KEY, creator_id BIGINT, status VARCHAR, visible VARCHAR,"
                + "title VARCHAR, description VARCHAR, tags VARCHAR, content_url VARCHAR, content_etag VARCHAR,"
                + "content_sha256 VARCHAR, publish_time TIMESTAMP)");
        execute("CREATE TABLE know_post_feed_versions(scope_key VARCHAR PRIMARY KEY, revision BIGINT)");
        execute("INSERT INTO users VALUES(7,'作者'),(9,'另一个作者')");
        insert(11, "published", "public", "2026-12-13", "食堂路线");
        insert(12, "published", "public", "2026-12-13", "食堂调查");
        insert(13, "published", "private", "2026-12-14", "私密文章");
        insert(14, "draft", "public", "2026-12-14", "未发布");
        insert(15, "deleted", "public", "2026-12-14", "已删除");
        insert(16, "published", "public", "2026-12-12", "早期文章");
        execute("INSERT INTO know_post_feed_versions VALUES('source:12',3)");
        when(revisions.supportsSourceRevision()).thenReturn(true);
        library = new CommunityLibrary(mapper, revisions, reader, recall);
    }

    @AfterEach
    void closeLibrary() {
        if (sql != null) sql.close();
    }

    @Test
    void nullPoolReturnsNewestPublicPostsAndExplicitSelectionsStayStrictAndOrdered() {
        assertEquals(List.of(12L, 11L, 16L), library.current(null).stream().map(CommunitySource::id).toList());
        assertTrue(mapper.assistantSources(List.of(), true).isEmpty());
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.current(List.of()));
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.current(List.of(11L, 13L)));
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.current(List.of(14L)));
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.current(List.of(15L)));
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.current(List.of(1_000L)));

        var bySelection = library.current(List.of(16L, 12L, 11L));
        assertEquals(List.of(16L, 12L, 11L), bySelection.stream().map(CommunitySource::id).toList());
        CommunitySource sample = bySelection.get(1);
        assertEquals("食堂调查", sample.title());
        assertEquals("作者", sample.author());
        assertEquals("说明", sample.description());
        assertEquals("[\"标签\"]", sample.tags());
        assertEquals("etag-12", sample.contentEtag());
        assertEquals("sha-12", sample.contentSha256());
        assertEquals(3, sample.revision());
        assertEquals(0, bySelection.getFirst().revision());
        verifyNoInteractions(reader);
    }

    @Test
    void fullIndexMayFindAnOldArticleAndNeverUsesStalePrivateHits() throws Exception {
        for (int i = 100; i < 405; i++) insert(i, "published", "public", "2026-12-15", "无关文章");
        assertFalse(library.current(null).stream().anyMatch(r -> r.id() == 11L));
        String question = "末班巴士";
        when(recall.find(question)).thenReturn(java.util.Optional.of(List.of(13L, 11L, 15L, 999L)));
        when(reader.read("url-11", "sha-11")).thenReturn("行程概述。".repeat(9000) + "末班巴士在十点发车。");
        var found = library.discover(question).block(DEADLINE);
        assertNotNull(found);
        assertEquals(List.of(11L), found.rows().stream().map(CommunitySource::id).toList());
        assertTrue(found.partial());
        verify(reader).read("url-11", "sha-11");
        verifyNoMoreInteractions(reader);
    }

    @Test
    void discoveryMarksThePoolPartialWhenItOnlyRanksTheThreeHundredNewest() throws Exception {
        try (var statement = sql.getConnection().prepareStatement(
                "INSERT INTO know_posts(id, creator_id, status, visible, title, publish_time)"
                        + " VALUES (?, 7, 'published', 'public', '测试', TIMESTAMP '2026-12-14 00:00:00')")) {
            for (int id = 100; id <= 404; id++) {
                statement.setInt(1, id);
                statement.addBatch();
            }
            statement.executeBatch();
        }
        var pool = library.current(null);
        assertEquals(301, pool.size());
        assertEquals(404L, pool.getFirst().id());
        assertEquals(104L, pool.getLast().id());
        when(reader.read(isNull(), isNull())).thenReturn("通用材料");
        var selection = library.discover("材料").block(DEADLINE);
        assertNotNull(selection);
        assertTrue(selection.partial());
        assertEquals(List.of(105L, 106L, 107L), selection.rows().stream().map(CommunitySource::id).toList());
        verify(reader, times(300)).read(isNull(), isNull());
    }

    @Test
    void publicVisibilityRoundTripMetadataChangesAndDeletionInvalidateEvenUncitedSources() throws Exception {
        var expected = library.current(List.of(12L, 11L));
        assertDoesNotThrow(() -> library.verify(expected));
        execute("UPDATE know_posts SET visible='private' WHERE id=11");
        mapper.advanceFeedRevisions(11L, 7L);
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(expected));

        execute("UPDATE know_posts SET visible='public' WHERE id=11");
        mapper.advanceFeedRevisions(11L, 7L);
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(expected));
        var afterRepublish = library.current(List.of(12L, 11L));
        assertNotEquals(expected.getLast().version(), afterRepublish.getLast().version());

        execute("UPDATE users SET nickname='新昵称' WHERE id=7");
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(afterRepublish));
        var afterRename = library.current(List.of(12L, 11L));
        assertEquals("新昵称", afterRename.getFirst().author());
        execute("UPDATE know_posts SET creator_id=9 WHERE id=11");
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(afterRename));
        var afterCreatorChange = library.current(List.of(12L, 11L));
        assertEquals(9L, afterCreatorChange.getLast().creatorId());
        assertNotEquals(afterRename.getLast().version(), afterCreatorChange.getLast().version());

        execute("UPDATE know_posts SET status='deleted' WHERE id=11");
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(afterCreatorChange));
        assertFalse(library.current(null).stream().anyMatch(row -> row.id() == 11));
        verifyNoInteractions(reader);
    }

    @Test
    void legacySchemaCanFilterPublicSourcesAndStillDetectContentChanges() throws Exception {
        execute("DROP TABLE know_post_feed_versions");
        when(revisions.supportsSourceRevision()).thenReturn(false);
        var original = library.current(List.of(12L));
        assertEquals(0, original.getFirst().revision());
        execute("UPDATE know_posts SET content_sha256='updated' WHERE id=12");
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(original));
        assertEquals("updated", library.current(List.of(12L)).getFirst().contentSha256());
        verifyNoInteractions(reader);
    }

    @Test
    void rankingCacheIsBoundToTheCurrentVersionAndNeverSuppliesAnswerEvidence() throws Exception {
        clearOtherPublicArticles();
        String ask = "换锅等了多久？";
        String firstBody = "换锅等了 18 分钟。\r\n这条记录只说本次经历。";
        when(reader.read("url-12", "sha-12")).thenReturn(firstBody, firstBody)
                .thenThrow(new IllegalStateException("stored object unavailable"));
        var selection = library.discover(ask).block(DEADLINE);
        assertNotNull(selection);
        assertFalse(selection.partial());
        assertEquals(List.of(12L), selection.rows().stream().map(CommunitySource::id).toList());
        assertEquals(selection, library.discover(ask).block(DEADLINE));
        verify(reader).read("url-12", "sha-12");

        var material = library.read(selection.rows()).block(DEADLINE);
        assertNotNull(material);
        assertEquals(ArticleBodyReader.sha256(firstBody.getBytes(StandardCharsets.UTF_8)), material.getFirst().pageSha());
        assertEquals(firstBody.replace("\r\n", "\n"), material.getFirst().body());
        var cold = CommunityOverview.extract(material.getFirst(), ask, 100);
        assertEquals(cold, CommunityOverview.extract(material.getFirst(), ask, 100));
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.read(selection.rows()).block(DEADLINE));
        verify(reader, times(3)).read("url-12", "sha-12");

        execute("UPDATE know_posts SET content_sha256='new-sha' WHERE id=12");
        assertThrows(CommunityLibrary.SourceChanged.class, () -> library.verify(selection.rows()));
        when(reader.read("url-12", "new-sha")).thenReturn("另一个完全不同的话题。");
        assertEquals(List.of(), library.discover(ask).block(DEADLINE).rows());
        verify(reader).read("url-12", "new-sha");
    }

    @Test
    void discoveryCanSkipUnreadableSourcesAndRecoverOnRetryButExplicitReadRejectsAnyMissingBody()
            throws Exception {
        execute("UPDATE know_posts SET visible='private' WHERE id=16");
        when(reader.read("url-12", "sha-12")).thenReturn("食堂写了五次等待。");
        when(reader.read("url-11", "sha-11"))
                .thenThrow(new IllegalStateException("stale SHA"))
                .thenReturn("", "食堂今天开放。");
        var available = library.discover("食堂").block(DEADLINE);
        assertNotNull(available);
        assertEquals(List.of(12L), available.rows().stream().map(CommunitySource::id).toList());
        assertTrue(available.partial());
        assertThrows(CommunityLibrary.SourceChanged.class,
                () -> library.read(library.current(List.of(12L, 11L))).block(DEADLINE));
        var recovered = library.discover("食堂").block(DEADLINE);
        assertNotNull(recovered);
        assertEquals(2, recovered.rows().size());
        assertFalse(recovered.partial());
        verify(reader, times(3)).read("url-11", "sha-11");
    }

    private void clearOtherPublicArticles() throws Exception {
        execute("UPDATE know_posts SET visible='private' WHERE id IN (11,16)");
    }

    private void insert(int id, String status, String visible, String date, String title) throws Exception {
        try (var statement = sql.getConnection().prepareStatement(
                "INSERT INTO know_posts VALUES(?,7,?,?,?,'说明','[\"标签\"]',?,?,?,?)")) {
            statement.setInt(1, id);
            statement.setString(2, status);
            statement.setString(3, visible);
            statement.setString(4, title);
            statement.setString(5, "url-" + id);
            statement.setString(6, "etag-" + id);
            statement.setString(7, "sha-" + id);
            statement.setDate(8, java.sql.Date.valueOf(date));
            statement.executeUpdate();
        }
        sql.clearCache();
    }

    private void execute(String sqlText) throws Exception {
        try (var statement = sql.getConnection().createStatement()) {
            statement.execute(sqlText);
        }
        sql.clearCache();
    }

    @Test
    void healthyMissOrOnlyRevokedHitsDoNotDownloadUnrelatedBodies() {
        when(recall.find("无关问题")).thenReturn(java.util.Optional.of(List.of()));
        when(recall.find("撤回文章")).thenReturn(java.util.Optional.of(List.of(13L, 15L)));
        var miss = library.discover("无关问题").block(DEADLINE);
        var revoked = library.discover("撤回文章").block(DEADLINE);
        assertEquals(new CommunityLibrary.Selection(List.of(), false), miss);
        assertEquals(new CommunityLibrary.Selection(List.of(), true), revoked);
        verifyNoInteractions(reader);
    }
}

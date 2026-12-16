package com.tongji.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.config.EsProperties;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.concurrent.RejectedExecutionException;

/**
 * RAG 索引构建服务：
 * - 将公开且已发布的知文切片并写入向量库
 * - 通过指纹（SHA256/ETag）判断是否需要重建，保证幂等
 * - 使用包含内容指纹的确定性 ID 写入切片，并检查同版本切片数
 */
@Service
@RequiredArgsConstructor
public class RagIndexService {
    private static final Logger log = LoggerFactory.getLogger(RagIndexService.class);
    // 向量库封装（Elasticsearch VectorStore），负责写入/检索向量
    private final VectorStore vectorStore;
    // 数据访问：根据 postId 查询知文详情（含 contentUrl、指纹等）
    private final KnowPostMapper knowPostMapper;
    // 直接使用 ES 客户端检查切片完整性
    private final ElasticsearchClient es;
    // ES 相关配置（索引名等）
    private final EsProperties esProps;
    private final ArticleBodyReader reader;

    static final String SCHEMA = "shawindowv1";
    private static final int LOCK_COUNT = 32;
    private final List<Object> locks = java.util.stream.IntStream.range(0, LOCK_COUNT)
            .mapToObj(i -> new Object()).toList();

    private enum IndexHealth { COMPLETE, MISSING, UNAVAILABLE }

    private record BuildResult(boolean complete, int written) {}
    private static final BuildResult INCOMPLETE = new BuildResult(false, 0);

    private final Scheduler warmups = Schedulers.newBoundedElastic(2, 64, "rag-preindex", 30, true);

    /** Best effort only. Missing versions can still be rebuilt by the reindex job. */
    public void preIndexAfterCommit(long postId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            scheduleWarmup(postId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                scheduleWarmup(postId);
            }
        });
    }

    private void scheduleWarmup(long postId) {
        try {
            warmups.schedule(() -> {
                try {
                    ensureCurrentIndex(postId);
                } catch (RuntimeException unavailable) {
                    log.warn("Could not pre-index post {} ({})", postId, unavailable.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException busy) {
            log.debug("Skipping pre-index for post {} because the queue is full", postId);
        }
    }

    @PreDestroy
    void close() {
        warmups.dispose();
    }

    // Retain the method descriptor used by earlier publish/update clients.
    public void ensureIndexed(long postId) {
        ensureCurrentIndex(postId);
    }

    boolean readyForReading(long postId, String sha) {
        return indexHealth(postId, sha, null) == IndexHealth.COMPLETE;
    }

    boolean ensureCurrentIndex(long postId) {
        return build(postId).complete();
    }

    public int reindexSinglePost(long postId) {
        return build(postId).written();
    }

    private BuildResult build(long postId) {
        synchronized (locks.get(Math.floorMod(postId, LOCK_COUNT))) {
            return buildCurrentVersion(postId);
        }
    }

    private BuildResult buildCurrentVersion(long postId) {
        KnowPostDetailRow row = knowPostMapper.findDetailById(postId);
        if (row == null) {
            log.warn("Post {} not found", postId);
            return INCOMPLETE;
        }

        // 仅索引公开的已发布知文
        if (!"published".equalsIgnoreCase(row.getStatus()) || !"public".equalsIgnoreCase(row.getVisible())) {
            log.warn("Post {} is not public/published, skip indexing", postId);
            return INCOMPLETE;
        }

        // 内容地址缺失则无法抓取正文
        if (!StringUtils.hasText(row.getContentUrl())) {
            log.warn("Post {} missing contentUrl or not found", postId);
            return INCOMPLETE;
        }

        // 指纹检测：如未变化则跳过重建
        String currentSha = row.getContentSha256();
        if (!StringUtils.hasText(currentSha)) return INCOMPLETE;
        currentSha = currentSha.toLowerCase(Locale.ROOT);
        String currentEtag = row.getContentEtag();
        IndexHealth health = indexHealth(postId, currentSha, null);
        if (health == IndexHealth.UNAVAILABLE) return INCOMPLETE;
        if (health == IndexHealth.COMPLETE) {
            log.info("Post {} already indexed with same fingerprint, skip", postId);
            return new BuildResult(true, 0);
        }

        // 抓取 Markdown 正文
        String text;
        try {
            text = reader.read(row.getContentUrl(), currentSha);
        } catch (RuntimeException ignored) {
            log.warn("Post {} content unavailable or outdated", postId);
            return INCOMPLETE;
        }
        if (!StringUtils.hasText(text)) {
            log.warn("Post {} content empty", postId);
            return INCOMPLETE;
        }

        // 先按 Markdown 标题切段，再做固定长度切片（带重叠）
        List<String> chunks = chunkMarkdown(text);

        // 组装 Document（文本 + 业务元数据），用于向量写入与检索过滤
        List<Document> docs = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            String cid = postId + "#" + i;
            Map<String, Object> meta = new HashMap<>();
            meta.put("postId", String.valueOf(postId));
            meta.put("chunkId", cid);
            meta.put("position", i);
            if (currentEtag != null) meta.put("contentEtag", currentEtag);
            meta.put("contentSha256", currentSha);
            meta.put("contentUrl", row.getContentUrl());
            if (row.getTitle() != null) meta.put("title", row.getTitle());
            meta.put("ragSchema", SCHEMA);
            meta.put("chunkCount", chunks.size());
            String documentId = postId + "#" + currentSha + "#" + SCHEMA + "#" + i;
            docs.add(new Document(documentId, chunks.get(i), meta));
        }
        try {
            // 批量写入向量库
            vectorStore.add(docs);
        } catch (Exception e) {
            log.error("VectorStore add failed: {}", e.getMessage());
            return INCOMPLETE;
        }
        if (!hasIndex()) return new BuildResult(false, docs.size());
        try {
            var refresh = es.indices().refresh(r -> r.index(esProps.getIndex()));
            if (refresh.shards().failed().longValue() > 0) return INCOMPLETE;
        } catch (Exception e) {
            log.warn("Could not refresh RAG index for post {}", postId, e);
            return INCOMPLETE;
        }
        return indexHealth(postId, currentSha, docs.size()) == IndexHealth.COMPLETE ? new BuildResult(true, docs.size()) : INCOMPLETE;
    }

    private boolean hasIndex() {
        return es != null && StringUtils.hasText(esProps.getIndex());
    }

    private IndexHealth indexHealth(long postId, String sha, Integer expected) {
        if (!hasIndex() || !StringUtils.hasText(sha)) return IndexHealth.MISSING;
        try {
            SearchResponse<Map> response = es.search(s -> s.index(esProps.getIndex()).size(1).timeout("3s")
                    .source(src -> src.filter(f -> f.includes("metadata.chunkCount")))
                    .trackTotalHits(t -> t.enabled(true)).allowPartialSearchResults(false)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("metadata.postId").value(Long.toString(postId))))
                            .filter(f -> f.term(t -> t.field("metadata.contentSha256").value(sha)))
                            .filter(f -> f.term(t -> t.field("metadata.ragSchema").value(SCHEMA))))), Map.class);
            if (response.timedOut() || response.shards().failed().intValue() > 0 || response.hits().total() == null) {
                return IndexHealth.UNAVAILABLE;
            }
            if (response.hits().hits().isEmpty()) return IndexHealth.MISSING;
            Map source = response.hits().hits().getFirst().source();
            if (source == null || !(source.get("metadata") instanceof Map<?, ?> metadata)
                    || !(metadata.get("chunkCount") instanceof Number count)) return IndexHealth.MISSING;
            return count.longValue() > 0 && response.hits().total().value() == count.longValue()
                    && (expected == null || count.longValue() == expected) ? IndexHealth.COMPLETE : IndexHealth.MISSING;
        } catch (co.elastic.clients.elasticsearch._types.ElasticsearchException e) {
            if ("index_not_found_exception".equals(e.error().type())) return IndexHealth.MISSING;
            log.warn("Could not verify RAG index completeness for post {}", postId, e);
            return IndexHealth.UNAVAILABLE;
        } catch (Exception e) {
            log.warn("Could not verify RAG index completeness for post {}", postId, e);
            return IndexHealth.UNAVAILABLE;
        }
    }

    /**
     * 按 Markdown 标题切段，再交由固定长度切片策略处理。
     */
    private List<String> chunkMarkdown(String text) {
        List<String> paras = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        StringBuilder buf = new StringBuilder();
        for (String line : lines) {
            boolean isHeader = line.startsWith("#");
            if (isHeader && !buf.isEmpty()) { // 遇到新的标题，收束上一段
                paras.add(buf.toString());
                buf.setLength(0);
            }
            buf.append(line).append('\n');
        }
        if (!buf.isEmpty()) paras.add(buf.toString());

        return getChunks(paras);
    }

    /**
     * 固定长度切片（每片 ≤ 800 字符），切片间 100 字符重叠：
     * - 兼顾检索召回与上下文连续性
     */
    private static List<String> getChunks(List<String> paras) {
        List<String> chunks = new ArrayList<>();
        for (String p : paras) {
            if (p.length() <= 800) {
                chunks.add(p);
            } else {
                int start = 0;
                while (start < p.length()) {
                    int end = Math.min(start + 800, p.length());
                    if (end < p.length() && Character.isHighSurrogate(p.charAt(end - 1))) end--;
                    chunks.add(p.substring(start, end));
                    if (end >= p.length()) break;
                    start = Math.max(end - 100, start + 1);
                    if (Character.isLowSurrogate(p.charAt(start))) start--;
                }
            }
        }
        return chunks;
    }
}
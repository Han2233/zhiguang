package com.tongji.search.index;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.boot.web.client.RestTemplateBuilder;
import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.tongji.knowpost.model.KnowPostFeedRow;

/**
 * 搜索索引写入服务：负责 upsert/软删 以及首次启动的索引回灌。
 */
@Service
@DependsOn("searchIndexInitializer")
@RequiredArgsConstructor
public class SearchIndexService {
    private static final Logger log = LoggerFactory.getLogger(SearchIndexService.class);
    private static final String INDEX = "zhiguang_content_index";
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    @Value("${zhiguang.search.reindex-existing:false}")
    private boolean reindexExisting;

    private final ElasticsearchClient es;
    private final KnowPostMapper knowPostMapper;
    private final CounterService counterService;
    private final ObjectMapper objectMapper;
    private final RestTemplate http = new RestTemplateBuilder()
            .setConnectTimeout(Duration.ofSeconds(3))
            .setReadTimeout(Duration.ofSeconds(5))
            .build();

    /**
     * 启动时填充空索引。已建索引仅在显式启用时按当前发布状态重建。
     */
    @PostConstruct
    public void ensureBackfill() {
        try {
            long cnt = es.count(c -> c.index(INDEX)).count();
            if (cnt > 0 && !reindexExisting) return;
            int limit = 500;
            int offset = 0;
            int failed = 0;
            while (true) {
                List<KnowPostFeedRow> rows = knowPostMapper.listFeedPublic(limit, offset);
                if (rows == null || rows.isEmpty()) {
                    // 没有更多数据，结束回灌
                    break;
                }
                for (KnowPostFeedRow r : rows) {
                    try {
                        syncKnowPost(r.getId());
                    } catch (RuntimeException e) {
                        failed++;
                        log.warn("Could not backfill search document {}: {}", r.getId(), e.getMessage());
                    }
                }
                offset += rows.size();
            }
            log.info("Search index backfill completed: {} visited, {} failed", offset, failed);
        } catch (Exception e) {
            log.warn("Search index backfill skipped: {}", e.getMessage());
        }
    }

    /** Apply the committed database state, including for old, duplicate and out-of-order events. */
    public void syncKnowPost(long id) {
        try {
            String documentId = String.valueOf(id);
            // Read the ES revision first: a concurrent delivery cannot overwrite a newer privacy change.
            GetResponse<Void> previous = es.get(g -> g.index(INDEX).id(documentId).source(src -> src.fetch(false)), Void.class);
            KnowPostDetailRow row = knowPostMapper.findDetailById(id);
            // A new draft has never been public. Publishing is the only transition out of draft before deletion.
            if (!previous.found() && row != null && "draft".equals(row.getStatus())) {
                return;
            }
            Map<String, Object> document = row != null && "published".equals(row.getStatus()) && "public".equals(row.getVisible())
                    ? publicDocument(row)
                    : Map.of("content_id", id, "status", "deleted");
            // A tombstone contains neither searchable content nor the completion field.
            IndexRequest.Builder<Map<String, Object>> request = new IndexRequest.Builder<Map<String, Object>>()
                    .index(INDEX).id(documentId).document(document).refresh(Refresh.WaitFor);
            if (previous.found()) {
                request.ifSeqNo(previous.seqNo()).ifPrimaryTerm(previous.primaryTerm());
            } else {
                request.opType(OpType.Create);
            }
            es.index(request.build());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not synchronize search index for post " + id, e);
        }
    }

    private Map<String, Object> publicDocument(KnowPostDetailRow row) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("content_id", row.getId());
        doc.put("content_type", row.getType());
        doc.put("title", row.getTitle());
        doc.put("description", row.getDescription());
        doc.put("author_id", row.getCreatorId());
        doc.put("author_avatar", row.getAuthorAvatar());
        doc.put("author_nickname", row.getAuthorNickname());
        doc.put("author_tag_json", row.getAuthorTagJson());
        if (row.getPublishTime() != null) {
            doc.put("publish_time", row.getPublishTime().toEpochMilli());
        }
        doc.put("status", row.getStatus());
        doc.put("tags", parseStringArray(row.getTags()));
        doc.put("img_urls", parseStringArray(row.getImgUrls()));
        if (row.getIsTop() != null) {
            doc.put("is_top", row.getIsTop());
        }

        // 正文缺失或对象存储暂时不可用时，仍可按标题和描述检索。
        String body = fetchContent(row.getContentUrl(), row.getContentSha256());
        if (body == null || body.isBlank()) {
            body = row.getDescription();
        }
        if (body != null) {
            doc.put("body", body);
        }

        Map<String, Long> counts = counterService.getCounts("knowpost", String.valueOf(row.getId()), List.of("like","fav"));
        doc.put("like_count", counts.getOrDefault("like", 0L));
        doc.put("favorite_count", counts.getOrDefault("fav", 0L));
        doc.put("view_count", 0L);

        if (row.getTitle() != null && !row.getTitle().isBlank()) {
            doc.put("title_suggest", row.getTitle());
        }
        return doc;
    }

    private String fetchContent(String url, String expectedSha) {
        if (url == null || url.isBlank()) {
            return null;
        }

        try {
            return http.execute(url, HttpMethod.GET,
                    request -> request.getHeaders().setAccept(List.of(MediaType.TEXT_HTML, MediaType.TEXT_PLAIN,
                            MediaType.APPLICATION_JSON)), response -> {
                        if (response.getHeaders().getContentLength() > MAX_BODY_BYTES) return null;
                        byte[] bytes = response.getBody().readNBytes(MAX_BODY_BYTES + 1);
                        if (bytes.length == 0 || bytes.length > MAX_BODY_BYTES || !matchesHash(bytes, expectedSha)) {
                            return null;
                        }
                        MediaType contentType = response.getHeaders().getContentType();
                        Charset headerCharset = contentType == null ? null : contentType.getCharset();
                        return new String(bytes, pickCharset(bytes, headerCharset, sniffHtmlCharset(bytes)));
                    });
        } catch (RestClientException | IllegalArgumentException e) {
            log.debug("Article body is unavailable; indexing its description");
            return null;
        }
    }

    private Charset pickCharset(byte[] bytes, Charset headerCharset, Charset metaCharset) {
        if (metaCharset != null) {
            return metaCharset;
        }
        if (headerCharset == null) {
            Charset utf8 = StandardCharsets.UTF_8;
            Charset gb18030 = Charset.forName("GB18030");
            return countReplacementChars(new String(bytes, utf8)) <= countReplacementChars(new String(bytes, gb18030)) ? utf8 : gb18030;
        }
        if (isLikelyWrongCharsetHeader(headerCharset)) {
            Charset utf8 = StandardCharsets.UTF_8;
            Charset gb18030 = Charset.forName("GB18030");
            int repUtf8 = countReplacementChars(new String(bytes, utf8));
            int repGb = countReplacementChars(new String(bytes, gb18030));
            int repHeader = countReplacementChars(new String(bytes, headerCharset));
            if (repUtf8 <= repGb && repUtf8 <= repHeader) return utf8;
            if (repGb <= repHeader) return gb18030;
        }
        return headerCharset;
    }

    private boolean isLikelyWrongCharsetHeader(Charset charset) {
        return StandardCharsets.ISO_8859_1.equals(charset) || StandardCharsets.US_ASCII.equals(charset);
    }

    private Charset sniffHtmlCharset(byte[] bytes) {
        int limit = Math.min(bytes.length, 8192);
        String head = new String(bytes, 0, limit, StandardCharsets.ISO_8859_1);
        Matcher m = Pattern.compile("charset\\s*=\\s*['\\\"]?([a-zA-Z0-9_\\-]+)", Pattern.CASE_INSENSITIVE).matcher(head);
        if (!m.find()) {
            return null;
        }
        String cs = m.group(1);
        if (cs == null || cs.isBlank()) {
            return null;
        }
        cs = cs.trim();
        if ("utf8".equalsIgnoreCase(cs)) {
            return StandardCharsets.UTF_8;
        }
        if ("gbk".equalsIgnoreCase(cs) || "gb2312".equalsIgnoreCase(cs) || "gb18030".equalsIgnoreCase(cs)) {
            return Charset.forName("GB18030");
        }
        try {
            return Charset.forName(cs);
        } catch (Exception e) {
            return null;
        }
    }

    private int countReplacementChars(String s) {
        if (s == null || s.isEmpty()) return 0;
        int cnt = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\uFFFD') cnt++;
        }
        return cnt;
    }

    private static boolean matchesHash(byte[] bytes, String expected) {
        if (expected == null || expected.isBlank()) return true;
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(sha).equalsIgnoreCase(expected);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 将 JSON 数组字符串解析为 List<String>；异常返回空列表。
     */
    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}

package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.service.KnowPostService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.knowpost.id.SnowflakeIdGenerator;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.knowpost.api.dto.KnowPostDetailResponse;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.counter.service.CounterService;
import com.tongji.storage.config.OssProperties;
import com.tongji.relation.outbox.OutboxMapper;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.cache.hotkey.HotKeyDetector;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class KnowPostServiceImpl implements KnowPostService {

    private final KnowPostMapper mapper;
    @Resource
    private final SnowflakeIdGenerator idGen;
    private final ObjectMapper objectMapper;
    private final OssProperties ossProperties;
    private final CounterService counterService;
    private final UserCounterService userCounterService;
    private final StringRedisTemplate redis;
    @Qualifier("knowPostDetailCache")
    private final Cache<String, KnowPostDetailResponse> knowPostDetailCache;
    private final HotKeyDetector hotKey;
    private static final Logger log = LoggerFactory.getLogger(KnowPostServiceImpl.class);
    private static final String PUBLIC_DETAIL_PREFIX = "knowpost:detail:v2:";
    private final RagIndexService ragIndexService;
    private final OutboxMapper outboxMapper;
    private final PublicFeedRevision feedRevision;

    // 手动编写构造器，Spring的@Qualifier直接标注在参数上（核心）
    public KnowPostServiceImpl(
            KnowPostMapper mapper,
            SnowflakeIdGenerator idGen,
            ObjectMapper objectMapper,
            OssProperties ossProperties,
            CounterService counterService,
            UserCounterService userCounterService,
            StringRedisTemplate redis,
            @Qualifier("knowPostDetailCache") Cache<String, KnowPostDetailResponse> knowPostDetailCache,
            HotKeyDetector hotKey,
            RagIndexService ragIndexService,
            OutboxMapper outboxMapper,
            PublicFeedRevision feedRevision) {
        this.mapper = mapper;
        this.idGen = idGen;
        this.objectMapper = objectMapper;
        this.ossProperties = ossProperties;
        this.counterService = counterService;
        this.userCounterService = userCounterService;
        this.redis = redis;
        this.knowPostDetailCache = knowPostDetailCache; // 带@Qualifier的参数赋值
        this.hotKey = hotKey;
        this.ragIndexService = ragIndexService;
        this.outboxMapper = outboxMapper;
        this.feedRevision = feedRevision;
    }

    /**
     * 创建草稿并返回新 ID。
     */
    @Transactional
    public long createDraft(long creatorId) {
        long id = idGen.nextId();
        Instant now = Instant.now();
        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .status("draft")
                .type("image_text")
                .visible("public")
                .isTop(false)
                .createTime(now)
                .updateTime(now)
                .build();
        mapper.insertDraft(post);
        enqueueSearchUpdate(id, "upsert");
        return id;
    }

    /**
     * 确认内容上传（写入 objectKey、etag、大小、校验和，并生成公共 URL）。
     */
    @Transactional
    public void confirmContent(long creatorId, long id, String objectKey, String etag, Long size, String sha256) {
        // 缓存双删
        invalidateCache(id);

        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .contentObjectKey(objectKey)
                .contentEtag(etag)
                .contentSize(size)
                .contentSha256(sha256)
                .contentUrl(publicUrl(objectKey))
                .updateTime(Instant.now())
                .build();

        int updated = mapper.updateContent(post);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }

        enqueueSearchUpdate(id, "upsert");
        invalidateCache(id);

        // 触发一次预索引（草稿阶段可能因可见性/状态被跳过）
        try {
            ragIndexService.ensureIndexed(id);
        } catch (Exception e) {
            log.warn("Pre-index after content confirm failed, post {}: {}", id, e.getMessage());
        }
        feedRevision.advancePost(id, creatorId);
    }

    /**
     * 更新元数据：标题、标签、可见性、置顶、图片列表等。
     */
    @Transactional
    public void updateMetadata(long creatorId, long id, String title, Long tagId, List<String> tags,
            List<String> imgUrls, String visible, Boolean isTop, String description) {
        invalidateCache(id);

        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .title(title)
                .tagId(tagId)
                .tags(toJsonOrNull(tags))
                .imgUrls(toJsonOrNull(imgUrls))
                .visible(visible)
                .isTop(isTop)
                .description(description)
                .type("image_text")
                .updateTime(Instant.now())
                .build();

        int updated = mapper.updateMetadata(post);

        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }

        enqueueSearchUpdate(id, "upsert");
        invalidateCache(id);
        feedRevision.advancePost(id, creatorId);
    }

    /**
     * 发布草稿，设置状态与发布时间。
     */
    @Transactional
    public void publish(long creatorId, long id) {
        int updated = mapper.publish(id, creatorId);

        if (updated == 0) {
            KnowPost existing = mapper.findById(id);
            if (existing != null && Long.valueOf(creatorId).equals(existing.getCreatorId())
                    && "published".equals(existing.getStatus())) {
                return;
            }
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        enqueueSearchUpdate(id, "upsert");
        try {
            userCounterService.incrementPosts(creatorId, 1);
        } catch (Exception ignored) {
        }

        // 发布成功后触发一次预索引，减少首次问答冷启动
        try {
            ragIndexService.ensureIndexed(id);
        } catch (Exception e) {
            log.warn("Pre-index after publish failed, post {}: {}", id, e.getMessage());
        }
        feedRevision.advancePost(id, creatorId);
    }

    /**
     * 设置置顶。
     */
    @Transactional
    public void updateTop(long creatorId, long id, boolean isTop) {
        invalidateCache(id);

        int updated = mapper.updateTop(id, creatorId, isTop);

        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }

        enqueueSearchUpdate(id, "upsert");
        invalidateCache(id);
        feedRevision.advancePost(id, creatorId);
    }

    /**
     * 设置可见性（权限）。
     */
    @Transactional
    public void updateVisibility(long creatorId, long id, String visible) {
        if (!isValidVisible(visible)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "可见性取值非法");
        }

        invalidateCache(id);

        int updated = mapper.updateVisibility(id, creatorId, visible);

        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }

        enqueueSearchUpdate(id, "upsert");
        invalidateCache(id);
        feedRevision.advancePost(id, creatorId);
    }

    /**
     * 软删除。
     */
    @Transactional
    public void delete(long creatorId, long id) {
        invalidateCache(id);

        int updated = mapper.softDelete(id, creatorId);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }

        enqueueSearchUpdate(id, "delete");
        invalidateCache(id);
        feedRevision.advancePost(id, creatorId);
    }

    private void enqueueSearchUpdate(long id, String operation) {
        String payload = objectMapper.createObjectNode()
                .put("entity", "knowpost").put("op", operation).put("id", id).toString();
        int written = outboxMapper.insert(idGen.nextId(), "knowpost", id, "KnowPostChanged", payload);
        if (written != 1) {
            throw new IllegalStateException("Could not enqueue search update for post " + id);
        }
    }

    private boolean isValidVisible(String visible) {
        if (visible == null) {
            return false;
        }

        return switch (visible) {
            case "public", "followers", "school", "private", "unlisted" -> true;
            default -> false;
        };
    }

    private String toJsonOrNull(List<String> list) {
        if (list == null) {
            return null;
        }

        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "JSON 处理失败");
        }
    }

    private String publicUrl(String objectKey) {
        String publicDomain = ossProperties.getPublicDomain();

        if (publicDomain != null && !publicDomain.isBlank()) {
            return publicDomain.replaceAll("/$", "") + "/" + objectKey;
        }

        return "https://" + ossProperties.getBucket() + "." + ossProperties.getEndpoint() + "/" + objectKey;
    }

    /** Authorize against the current article before looking at either shared cache. */
    @Override
    @Transactional(readOnly = true)
    public KnowPostDetailResponse getDetail(long id, Long viewerId) {
        boolean versioned = feedRevision.supportsSourceRevision();
        KnowPostSource source = mapper.findSourceById(id, versioned);
        if (source == null || "deleted".equals(source.status())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "内容不存在");
        }

        KnowPostDetailResponse base;
        if (!source.isPublic() || !versioned) {
            if (!source.isPublic() && (viewerId == null || !viewerId.equals(source.creatorId()))) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "无权限查看");
            }
            // Only public, versioned rows may enter a shared cache. Older schemas still serve live details.
            base = readDetail(source);
        } else {
            String key = PUBLIC_DETAIL_PREFIX + id + ":" + source.version();
            base = knowPostDetailCache.getIfPresent(key);
            if (base == null) {
                // One loader per article version, shared by readers within this process.
                base = knowPostDetailCache.get(key, k -> loadPublicDetail(source, k));
            } else {
                recordHotKeyAndExtendTtl(id, key);
                log.debug("detail source=local key={}", key);
            }
        }
        return enrichDetailResponse(base, viewerId);
    }

    private KnowPostDetailResponse loadPublicDetail(KnowPostSource source, String key) {
        String cached = redis.opsForValue().get(key);
        if (cached != null) {
            try {
                KnowPostDetailResponse base = objectMapper.readValue(cached, KnowPostDetailResponse.class);
                if (base != null && "public".equals(base.visible()) && source.id().toString().equals(base.id())
                        && String.valueOf(source.creatorId()).equals(base.authorId())) {
                    recordHotKeyAndExtendTtl(source.id(), key);
                    log.debug("detail source=page key={}", key);
                    return base;
                }
            } catch (JsonProcessingException e) {
                log.debug("Ignoring unreadable public detail cache entry {}", key, e);
            }
        }

        KnowPostDetailResponse base = readDetail(source);
        try {
            int jitteredTtl = 60 + ThreadLocalRandom.current().nextInt(30);
            int hotTtl = hotKey.ttlForPublic(60, "knowpost:" + source.id());
            redis.opsForValue().set(key, objectMapper.writeValueAsString(base),
                    Duration.ofSeconds(Math.max(jitteredTtl, hotTtl)));
        } catch (JsonProcessingException | org.springframework.dao.DataAccessException e) {
            log.debug("Could not fill public detail cache for {}", key, e);
        }
        log.debug("detail source=db key={}", key);
        return base;
    }

    private KnowPostDetailResponse readDetail(KnowPostSource source) {
        KnowPostDetailRow row = mapper.findDetailById(source.id());
        if (row == null || "deleted".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "内容不存在");
        }
        // Also check the full row: a change between reads must never put a private row in the public loader.
        boolean stillPublic = "published".equals(row.getStatus()) && "public".equals(row.getVisible());
        if (!Objects.equals(source.creatorId(), row.getCreatorId()) || (source.isPublic() && !stillPublic)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "无权限查看");
        }
        return new KnowPostDetailResponse(
                String.valueOf(row.getId()), row.getTitle(), row.getDescription(), row.getContentUrl(),
                parseStringArray(row.getImgUrls()), parseStringArray(row.getTags()), String.valueOf(row.getCreatorId()),
                row.getAuthorAvatar(), row.getAuthorNickname(), row.getAuthorTagJson(), null, null, null, null,
                row.getIsTop(), row.getVisible(), row.getType(), row.getPublishTime());
    }

    private KnowPostDetailResponse enrichDetailResponse(KnowPostDetailResponse base, Long uid) {
        Map<String, Long> counts = counterService.getCounts("knowpost", base.id(), List.of("like", "fav"));
        long likeCount = counts.getOrDefault("like", 0L);
        long favoriteCount = counts.getOrDefault("fav", 0L);

        // 2. 获取用户维度的状态（是否已点赞/收藏）
        // 这部分数据是个性化的，不能存入公共缓存
        Boolean liked = uid != null && counterService.isLiked("knowpost", base.id(), uid);
        Boolean faved = uid != null && counterService.isFaved("knowpost", base.id(), uid);

        // 3. 构造新的 Record 对象返回
        return new KnowPostDetailResponse(
                base.id(),
                base.title(),
                base.description(),
                base.contentUrl(),
                base.images(),
                base.tags(),
                base.authorId(),
                base.authorAvatar(),
                base.authorNickname(),
                base.authorTagJson(),
                likeCount,
                favoriteCount,
                liked,
                faved,
                base.isTop(),
                base.visible(),
                base.type(),
                base.publishTime());
    }

    /** Extend the detail entry when it is hot. Feed fragments have their own page-level renewal. */
    private void recordHotKeyAndExtendTtl(long id, String detailPageKey) {
        String hotKeyId = "knowpost:" + id;
        hotKey.record(hotKeyId);
        int target = hotKey.ttlForPublic(60, hotKeyId);
        Long detailTtl = redis.getExpire(detailPageKey);
        if (detailTtl != null && detailTtl >= 0 && detailTtl < target) {
            redis.expire(detailPageKey, Duration.ofSeconds(target));
        }
    }

    private void invalidateCache(long id) {
        // Evict the legacy unversioned layout during rollout. New keys expire and are isolated by version.
        String pageKey = "knowpost:detail:" + id + ":v1";
        redis.delete(pageKey);

        knowPostDetailCache.invalidate(pageKey);
    }

    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank())
            return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}

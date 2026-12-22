package com.tongji.knowpost.service.impl;

import com.tongji.knowpost.service.KnowPostFeedService;
import com.tongji.knowpost.cache.PublicFeedCache;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.counter.service.CounterService;
import com.tongji.counter.service.OptionalCounterReads;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.cache.hotkey.HotKeyDetector;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class KnowPostFeedServiceImpl implements KnowPostFeedService {

    private final KnowPostMapper mapper;
    private final PublicFeedCache publicFeed;
    private final PublicFeedRevision revisions;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CounterService counterService;
    private final OptionalCounterReads interactions = new OptionalCounterReads();
    private final Cache<String, FeedPageResponse> feedMineCache;
    private final HotKeyDetector hotKey;
    private static final Logger log = LoggerFactory.getLogger(KnowPostFeedServiceImpl.class);

    /**
     * 构造函数：注入 Mapper、Redis、对象映射器、计数服务与本地缓存。
     * 
     * @param mapper          数据访问层
     * @param redis           Redis 客户端
     * @param objectMapper    JSON 序列化/反序列化器
     * @param counterService  点赞/收藏计数服务
     * @param feedMineCache   我的发布 Feed 本地缓存
     * @param hotKey          热点 Key 检测器，用于动态延长 TTL
     */
    @Autowired
    public KnowPostFeedServiceImpl(
            KnowPostMapper mapper,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            CounterService counterService,
            @Qualifier("feedMineCache") Cache<String, FeedPageResponse> feedMineCache,
            HotKeyDetector hotKey, PublicFeedCache publicFeed, PublicFeedRevision revisions) {
        this.publicFeed = publicFeed;
        this.revisions = revisions;
        this.mapper = mapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.counterService = counterService;
        this.feedMineCache = feedMineCache;
        this.hotKey = hotKey;
    }

    /** Shared cache entries hold ordered public metadata only. */
    @Override
    public FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable) {
        int safeSize = Math.clamp(size, 1, 50);
        int safePage = Math.max(page, 1);
        PublicFeedCache.Page cached = publicFeed.get(safePage, safeSize);
        return new FeedPageResponse(enrich(mapRowsToItems(cached.rows(), false), currentUserIdNullable),
                safePage, safeSize, cached.hasMore());
    }

    /**
     * 为本次响应批量读取最新的计数和用户点赞、收藏状态。
     * 不改写底层缓存，避免不同用户状态互相污染。
     * 
     * @param base 基础列表（含计数）
     * @param uid  用户 ID（可空）
     * @return 叠加 liked/faved 的列表
     */
    private List<FeedItemResponse> enrich(List<FeedItemResponse> base, Long uid) {
        List<FeedItemResponse> out = new ArrayList<>(base.size());

        if (base.isEmpty()) return out;
        List<String> ids = base.stream().map(FeedItemResponse::id).toList();
        var pageCounts = interactions.read(() ->
                counterService.getCountsBatch("knowpost", ids, List.of("like", "fav")));
        var actions = interactions.read(() -> counterService.getViewerActionsBatch("knowpost", ids, uid));
        for (FeedItemResponse it : base) {
            var viewer = actions.map(flags -> flags.getOrDefault(it.id(), CounterService.ViewerActions.NONE));
            var counts = pageCounts.map(values -> values.get(it.id()));
            out.add(new FeedItemResponse(
                    it.id(),
                    it.title(),
                    it.description(),
                    it.coverImage(),
                    it.tags(),
                    it.authorAvatar(),
                    it.authorNickname(),
                    it.tagJson(),
                    counts.map(values -> values.getOrDefault("like", 0L)).orElse(null),
                    counts.map(values -> values.getOrDefault("fav", 0L)).orElse(null),
                    viewer.map(CounterService.ViewerActions::liked).orElse(null),
                    viewer.map(CounterService.ViewerActions::faved).orElse(null),
                    it.isTop()));
        }
        return out;
    }

    /**
     * 获取当前用户自己发布的知文列表（按发布时间倒序）。
     * 缓存策略：本地 Caffeine + Redis 页面缓存（TTL 更短）。
     * 返回的每条目包含 isTop 字段以表示是否置顶。
     * 
     * @param userId 当前用户 ID
     * @param page   页码（≥1）
     * @param size   每页数量（1~50）
     * @return 带分页信息的个人发布列表
     */
    public FeedPageResponse getMyPublished(long userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        int safePage = Math.max(page, 1);
        OptionalLong revision = revisions.currentForAuthor(userId);
        if (revision.isEmpty()) {
            return withCurrentCounts(loadMine(userId, safePage, safeSize), userId);
        }
        String key = "feed:mine:v3:r" + revision.getAsLong() + ":" + userId + ":" + safeSize + ":" + safePage;
        FeedPageResponse pageData = feedMineCache.getIfPresent(key);
        if (pageData != null) {
            hotKey.record(key);
            maybeExtendTtlMine(key);
        } else {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                try {
                    pageData = objectMapper.readValue(cached, FeedPageResponse.class);
                    feedMineCache.put(key, pageData);
                    hotKey.record(key);
                    maybeExtendTtlMine(key);
                } catch (Exception e) {
                    log.debug("Could not read my feed cache for {}", key, e);
                }
            }
            if (pageData == null) {
                pageData = loadMine(userId, safePage, safeSize);
                feedMineCache.put(key, pageData);
                try {
                    redis.opsForValue().set(key, objectMapper.writeValueAsString(pageData),
                            Duration.ofSeconds(30 + ThreadLocalRandom.current().nextInt(20)));
                    hotKey.record(key);
                } catch (Exception e) {
                    log.debug("Could not fill my feed cache for {}", key, e);
                }
            }
        }
        return withCurrentCounts(pageData, userId);
    }

    private FeedPageResponse loadMine(long userId, int page, int size) {
        long offset = (page - 1L) * size;
        if (offset > Integer.MAX_VALUE) return new FeedPageResponse(List.of(), page, size, false);
        List<KnowPostFeedRow> rows = mapper.listMyPublished(userId, size + 1, (int) offset);
        boolean hasMore = rows.size() > size;
        return new FeedPageResponse(mapRowsToItems(hasMore ? rows.subList(0, size) : rows, true), page, size, hasMore);
    }

    private FeedPageResponse withCurrentCounts(FeedPageResponse data, long userId) {
        return new FeedPageResponse(enrich(data.items(), userId), data.page(), data.size(), data.hasMore());
    }

    /**
     * 解析 JSON 数组字符串为 List<String>。
     * 
     * @param json JSON 数组字符串
     * @return 字符串列表；解析失败或空字符串返回空列表
     */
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

    /**
     * 将数据库行映射为响应条目。
     * 静态资料可缓存。计数和个人互动状态在每次响应时读取。
     * 
     * @param rows           查询结果行
     * @param includeIsTop   是否在响应中包含 isTop
     * @return 条目列表
     */
    private List<FeedItemResponse> mapRowsToItems(List<KnowPostFeedRow> rows, boolean includeIsTop) {
        List<FeedItemResponse> items = new ArrayList<>(rows.size());

        for (KnowPostFeedRow r : rows) {
            List<String> tags = parseStringArray(r.getTags());
            List<String> imgs = parseStringArray(r.getImgUrls());
            String cover = imgs.isEmpty() ? null : imgs.getFirst();

            String id = String.valueOf(r.getId());
            Boolean isTop = includeIsTop ? r.getIsTop() : null;

            items.add(new FeedItemResponse(
                    id,
                    r.getTitle(),
                    r.getDescription(),
                    cover,
                    tags,
                    r.getAuthorAvatar(),
                    r.getAuthorNickname(),
                    r.getAuthorTagJson(),
                    null, null, null, null,
                    isTop));
        }
        return items;
    }

    /**
     * 根据热点级别动态延长“我的发布”页面缓存 TTL。
     * 
     * @param key 页面缓存 Key
     */
    private void maybeExtendTtlMine(String key) {
        int baseTtl = 30;
        int target = hotKey.ttlForMine(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, Duration.ofSeconds(target));
        }
    }
}

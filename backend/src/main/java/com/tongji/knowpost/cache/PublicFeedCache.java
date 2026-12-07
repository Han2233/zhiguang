package com.tongji.knowpost.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.cache.config.CacheProperties;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class PublicFeedCache {
    private static final Logger log = LoggerFactory.getLogger(PublicFeedCache.class);
    private final Cache<Key, Page> local;
    private final Cache<String, AtomicLong> renewalTimes;
    private final KnowPostMapper mapper;
    private final PublicFeedRevision revisions;
    private final PublicFeedRedisCache remote;
    private final HotKeyDetector hotKey;
    private final Executor background;

    public PublicFeedCache(KnowPostMapper mapper, PublicFeedRevision revisions, PublicFeedRedisCache remote,
                           CacheProperties properties, HotKeyDetector hotKey, @Qualifier("taskExecutor") Executor background) {
        this.mapper = mapper;
        this.revisions = revisions;
        this.remote = remote;
        this.hotKey = hotKey;
        this.background = background;
        var config = properties.getL2().getPublicCfg();
        local = Caffeine.newBuilder().maximumSize(config.getMaxSize())
                .expireAfterWrite(Duration.ofSeconds(config.getTtlSeconds())).build();
        renewalTimes = Caffeine.newBuilder().maximumSize(config.getMaxSize())
                .expireAfterAccess(Duration.ofSeconds(properties.getHotkey().getWindowSeconds())).build();
    }

    public record Page(List<KnowPostFeedRow> rows, boolean hasMore) {
        public Page { rows = List.copyOf(rows); }
    }

    record Key(long revision, int page, int size) {
        private String prefix() { return "feed:public:v3:" + revision + ":"; }
        String pageKey() { return prefix() + "page:" + size + ":" + page; }
        String membersKey() { return prefix() + "members:" + size + ":" + page; }
        String itemPrefix() { return prefix() + "item:"; }
    }

    record Ttls(int page, int members, int item) {
        List<String> arguments() {
            return List.of(Integer.toString(page), Integer.toString(members), Integer.toString(item));
        }
    }

    public Page get(int page, int size) {
        OptionalLong revision = revisions.current();
        if (revision.isEmpty()) return database(page, size);
        var key = new Key(revision.getAsLong(), page, size);
        Page result = local.getIfPresent(key);
        if (result == null) {
            // Caffeine runs one loader per key and concurrent readers receive the same completed page.
            result = local.get(key, this::load);
        } else {
            log.debug("public-feed source=local key={}", key.pageKey());
        }
        recordHeat(key, result);
        return result;
    }

    private Page load(Key key) {
        try {
            var hit = remote.read(key, ttls(0).page());
            if (hit.isPresent()) {
                log.debug("public-feed source={} key={}", hit.get().source(), key.pageKey());
                return hit.get().page();
            }
        } catch (Exception e) {
            log.warn("Could not read public feed cache for {}", key.pageKey(), e);
        }
        Page result = database(key.page(), key.size());
        background.execute(() -> {
            try {
                remote.store(key, result, ttls(0));
            } catch (Exception e) {
                log.warn("Could not fill public feed cache for {}", key.pageKey(), e);
            }
        });
        return result;
    }

    private Page database(int page, int size) {
        List<KnowPostFeedRow> rows = mapper.listFeedPublic(size + 1, (page - 1L) * size);
        boolean more = rows.size() > size;
        log.debug("public-feed source=db page={} size={} hasMore={}", page, size, more);
        return new Page(more ? rows.subList(0, size) : rows, more);
    }

    private void recordHeat(Key key, Page page) {
        String heatKey = "feed:public:heat:" + key.size() + ":" + key.page();
        AtomicLong next = renewalTimes.get(heatKey, ignored -> new AtomicLong());
        hotKey.record(heatKey);
        int extension = hotKey.ttlForPublic(0, heatKey);
        if (extension == 0) return;
        long now = System.currentTimeMillis();
        long previous = next.get();
        if (now < previous || !next.compareAndSet(previous, now + 10_000)) return;
        background.execute(() -> {
            try {
                remote.renew(key, page, ttls(extension));
            } catch (Exception e) {
                log.warn("Could not renew public feed cache for {}", key.pageKey(), e);
            }
        });
    }

    private static Ttls ttls(int extension) {
        var jitter = ThreadLocalRandom.current();
        return new Ttls(45 + extension + jitter.nextInt(15), 105 + extension + jitter.nextInt(15),
                150 + extension + jitter.nextInt(15));
    }
}

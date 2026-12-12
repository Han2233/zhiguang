package com.tongji.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.cache.config.CacheProperties;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.impl.CounterServiceImpl;
import com.tongji.knowpost.cache.PublicFeedCache;
import com.tongji.knowpost.cache.PublicFeedRedisCache;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.knowpost.service.impl.KnowPostFeedServiceImpl;
import io.lettuce.core.RedisClient;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import java.util.concurrent.atomic.LongAdder;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FeedReadBenchmarkIT {
    static final int SIZE = 20, CALLERS = 100, ACCOUNTS = 8;
    static final long UID = 1701, FIRST_ID = 388302262587494400L;
    static final List<String> METRICS = List.of("like", "fav");
    static final List<String> IDS = IntStream.range(0, SIZE).mapToObj(i -> Long.toString(FIRST_ID + i)).toList();
    static final String CLIENT = "zhg-feed-bench";
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final List<KnowPostFeedRow> metadata = IntStream.rangeClosed(0, SIZE).mapToObj(i -> {
        var row = new KnowPostFeedRow();
        row.setId(FIRST_ID + i);
        row.setTitle("fixture " + i);
        row.setTags("[\"fixture\"]");
        return row;
    }).toList();

    final Map<String,LongAdder> issued = new ConcurrentHashMap<>();
    StringRedisTemplate redis;
    CounterServiceImpl counters;
    RedisCommands<String,String> admin;

    @Test void measure() throws Exception {
        int port = Integer.parseInt(Objects.requireNonNull(System.getenv("ZG_BENCH_PORT")));
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port),
                LettuceClientConfiguration.builder().clientName(CLIENT).build());
        var observer = RedisClient.create("redis://127.0.0.1:" + port);
        try (var conn = observer.connect()) {
            factory.afterPropertiesSet();
            var observerHook = new CommandListener() {
                public void commandStarted(CommandStartedEvent event) {
                    issued.computeIfAbsent(event.getCommand().getType().name(), ignored -> new LongAdder()).increment();
                }
            };
            factory.getRequiredNativeClient().addListener(observerHook);
            redis = new StringRedisTemplate(factory);
            admin = conn.sync();
            assertEquals(0, admin.dbsize(), "run only against a new disposable database");
            counters = new CounterServiceImpl(redis, null, null, null);
            seedCounts();
            var results = new LinkedHashMap<String,Object>();
            results.put("git", System.getenv("ZG_BENCH_SHA"));
            results.put("redis_image", System.getenv("ZG_BENCH_IMAGE"));
            results.put("redis_version", System.getenv("ZG_BENCH_REDIS_VERSION"));
            results.put("java", System.getProperty("java.runtime.version"));
            results.put("started_at", java.time.Instant.now().toString());
            results.put("command_profile", reads(true, 2, 4));
            factory.getRequiredNativeClient().removeListener(observerHook);
            results.put("counter_comparison", reads(false, 10, 30));
            results.put("cold_page", cold());
            results.put("tier_checks", tiers());
            json.writerWithDefaultPrettyPrinter().writeValue(Path.of(System.getenv("ZG_BENCH_RESULT")).toFile(),results);
        } finally {
            factory.destroy();
            observer.shutdown();
        }
    }

    record View(long likes, long favorites, boolean liked, boolean faved) {}
    boolean liked(int row, int reader) { return (row + reader) % 3 == 0; }
    boolean faved(int row, int reader) { return (row * 2 + reader) % 5 == 0; }

    View expected(int row, Long viewer) {
        long likes = IntStream.range(0, ACCOUNTS).filter(u -> liked(row, u)).count();
        long favs = IntStream.range(0, ACCOUNTS).filter(u -> faved(row, u)).count();
        return new View(likes, favs, viewer != null && liked(row, (int)(viewer-UID)),
                viewer != null && faved(row, (int)(viewer-UID)));
    }
    void seedCounts() {
        for (int i=0;i<SIZE;i++) {
            String id = IDS.get(i);
            for (int u=0;u<ACCOUNTS;u++) {
                if (liked(i,u)) redis.opsForValue().setBit("bm:like:knowpost:"+id+":0", UID+u,true);
                if (faved(i,u)) redis.opsForValue().setBit("bm:fav:knowpost:"+id+":0", UID+u,true);
            }
            View counts = expected(i,null);
            byte[] bytes = ByteBuffer.allocate(20).putInt(0).putInt((int) counts.likes())
                    .putInt((int) counts.favorites()).putInt(0).putInt(0).array();
            byte[] key = ("cnt:v1:knowpost:"+id).getBytes(StandardCharsets.US_ASCII);
            redis.execute((RedisCallback<Boolean>) c -> c.stringCommands().set(key,bytes));
        }
    }

    List<View> read(boolean batch, long user) {
        var out = new ArrayList<View>();
        if (batch) {
            var page = counters.getCountsBatch("knowpost", IDS, METRICS);
            var actions = counters.getViewerActionsBatch("knowpost", IDS, user);
            for (String id: IDS) {
                var v = actions.get(id);
                out.add(new View(page.get(id).get("like"),page.get(id).get("fav"), v.liked(),v.faved()));
            }
        } else {
            for (String id: IDS) {
                var v = counters.getCounts("knowpost",id,METRICS);
                out.add(new View(v.get("like"),v.get("fav"),counters.isLiked("knowpost",id,user),counters.isFaved("knowpost",id,user)));
            }
        }
        return out;
    }

    // Count commands actually dispatched by the application's own Lettuce client.
    // Calls made by Redis inside Lua stay server-side.
    Map<String,Long> commandSnapshot() {
        Map<String,Long> counts = new TreeMap<>();
        issued.forEach((name, n) -> counts.put(name, n.sum()));
        return counts;
    }
    record Sample(double ms, Map<String,Long> clientCommands) {}
    Sample sample(boolean batch, long user, boolean traceCommands) {
        var before = traceCommands ? commandSnapshot() : Map.<String,Long>of();
        long start = System.nanoTime();
        var got = read(batch,user);
        long elapsed = System.nanoTime()-start;
        Map<String,Long> commands = null;
        if (traceCommands) {
            commands = commandSnapshot();
            commands.replaceAll((name, n) -> n - before.getOrDefault(name, 0L));
            commands.values().removeIf(n -> n == 0);
            assertEquals(batch ? Map.of("MGET", 1L, "EVAL", 1L) : Map.of("GET", 20L, "GETBIT", 40L), commands);
        }
        assertEquals(IntStream.range(0,SIZE).mapToObj(i -> expected(i,user)).toList(), got);
        return new Sample(elapsed / 1_000_000.0, commands);
    }
    record Pair(int round, String first, Sample sequential, Sample batch) {}
    List<Pair> reads(boolean traceCommands, int warm, int measured) {
        var out = new ArrayList<Pair>();
        for (int i=0;i<warm+measured;i++) {
            boolean firstBatch = i%2==1;
            // Keep the identity fixed across each A/B pair.
            long user = UID + (i%ACCOUNTS);
            var first = sample(firstBatch,user,traceCommands);
            var second = sample(!firstBatch,user,traceCommands);
            if (i>=warm) out.add(new Pair(i-warm+1,firstBatch?"batch":"sequential",
                    firstBatch?second:first,firstBatch?first:second));
        }
        return out;
    }

    class Fixture {
        final KnowPostMapper mapper = mock(KnowPostMapper.class);
        final AtomicInteger queries = new AtomicInteger();
        final AtomicInteger revisionQueries = new AtomicInteger();
        final CacheProperties config = new CacheProperties();
        final long revision;
        Fixture(long revision, boolean enabled, boolean overlap) {
            this.revision=revision;
            when(mapper.hasFeedVersionTable()).thenReturn(enabled);
            when(mapper.feedRevision("public")).thenAnswer(call -> {revisionQueries.incrementAndGet(); return revision;});
            when(mapper.listFeedPublic(SIZE+1,0L)).thenAnswer(call -> {
                queries.incrementAndGet();
                if (overlap) Thread.sleep(10);
                return metadata;
            });
        }
        PublicFeedCache instance() {
            return new PublicFeedCache(mapper,new PublicFeedRevision(mapper),new PublicFeedRedisCache(redis,json),
                    config,new HotKeyDetector(config), Runnable::run);
        }
        String key(String name) { return "feed:public:v3:"+revision+":"+name; }
    }
    void checkPage(PublicFeedCache.Page p) {
        assertTrue(p.hasMore());
        assertEquals(IDS,p.rows().stream().map(r -> Long.toString(r.getId())).toList());
    }
    record Burst(int contentMapperCalls,int revisionMapperCalls,int callers) {}
    Burst burst(ExecutorService pool, long revision, boolean enabled) throws Exception {
        var f = new Fixture(revision,enabled,true);
        var cache=f.instance();
        var start = new CyclicBarrier(CALLERS);
        var jobs = new ArrayList<Future<PublicFeedCache.Page>>();
        for (int u=0;u<CALLERS;u++) {
            jobs.add(pool.submit(() -> {start.await(20,TimeUnit.SECONDS);return cache.get(1,SIZE);}));
        }
        for (var job:jobs) checkPage(job.get(20,TimeUnit.SECONDS));
        assertEquals(enabled?1:CALLERS,f.queries.get());
        assertEquals(enabled?CALLERS:0,f.revisionQueries.get());
        return new Burst(f.queries.get(),f.revisionQueries.get(),CALLERS);
    }
    record BurstPair(int round, String first, Burst bypass, Burst cache) {}
    List<BurstPair> cold() throws Exception {
        var out = new ArrayList<BurstPair>();
        try (var pool=Executors.newFixedThreadPool(CALLERS)) {
            for(int i=0;i<10;i++) {
                boolean cachedFirst=i%2==1;
                var a=burst(pool,900000+i*2,cachedFirst);
                var b=burst(pool,900001+i*2,!cachedFirst);
                if(i>=2) out.add(new BurstPair(i-1,cachedFirst?"cache":"bypass",cachedFirst?b:a,cachedFirst?a:b));
            }
        }
        return out;
    }

    Map<String,Object> tiers() {
        var f=new Fixture(999990,true,false);
        PublicFeedCache local=f.instance();
        String page=f.key("page:"+SIZE+":1"), members=f.key("members:"+SIZE+":1");
        checkPage(local.get(1,SIZE));
        int dbCold=f.queries.get();
        redis.rename(page,page+":park");
        redis.rename(members,members+":park");
        checkPage(local.get(1,SIZE));
        int dbLocal=f.queries.get()-dbCold;
        redis.rename(page+":park",page);
        checkPage(f.instance().get(1,SIZE));
        int dbPage=f.queries.get()-dbCold-dbLocal;
        redis.rename(members+":park",members);
        redis.delete(page);
        checkPage(f.instance().get(1,SIZE));
        int dbFragments=f.queries.get()-dbCold-dbLocal-dbPage;
        redis.delete(page);
        redis.delete(f.key("item:"+IDS.getFirst()));
        checkPage(f.instance().get(1,SIZE));
        int dbIncomplete=f.queries.get()-dbCold-dbLocal-dbPage-dbFragments;
        assertEquals(List.of(1,0,0,0,1),List.of(dbCold,dbLocal,dbPage,dbFragments,dbIncomplete));
        var svc=new KnowPostFeedServiceImpl(f.mapper,redis,json,counters,Caffeine.newBuilder().build(),
                new HotKeyDetector(f.config),f.instance(),new PublicFeedRevision(f.mapper));
        int accountsChecked=0;
        for (Long viewer:Arrays.asList(UID,UID+1,null)) {
            var feed=svc.getPublicFeed(1,SIZE,viewer);
            assertEquals(IDS,feed.items().stream().map(it->it.id()).toList());
            for (int i=0;i<SIZE;i++) {
                var it=feed.items().get(i);
                assertEquals(expected(i,viewer),new View(it.likeCount(),it.favoriteCount(),it.liked(),it.faved()));
            }
            accountsChecked++;
        }
        return Map.of("cold",dbCold,"L1",dbLocal,"L2",dbPage,"L3",dbFragments,"missing_fragment",dbIncomplete,
                "viewer_responses_verified",accountsChecked,"items_per_viewer",SIZE);
    }
}

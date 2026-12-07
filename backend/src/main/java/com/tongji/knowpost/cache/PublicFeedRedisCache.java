package com.tongji.knowpost.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.cache.PublicFeedCache.Key;
import com.tongji.knowpost.cache.PublicFeedCache.Page;
import com.tongji.knowpost.cache.PublicFeedCache.Ttls;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Metadata only. Each operation uses one command on the configured standalone Redis. */
@Component
public class PublicFeedRedisCache {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public PublicFeedRedisCache(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    // The ordered index holds decimal IDs as strings (Snowflake IDs exceed Lua's exact integer range).
    private static final byte[] READ = bytes("""
            local page = redis.call('GET', KEYS[1])
            if page then return {'page', page} end
            local raw = redis.call('GET', KEYS[2])
            if not raw then return {} end
            local ok, index = pcall(cjson.decode, raw)
            if not ok or type(index) ~= 'table' or type(index.ids) ~= 'table'
                or type(index.hasMore) ~= 'boolean' or #index.ids > tonumber(ARGV[3]) then return {} end
            local rows = {}
            for i, id in ipairs(index.ids) do
                if type(id) ~= 'string' or not id:match('^%d+$') then return {} end
                rows[i] = redis.call('GET', ARGV[1] .. id)
                if not rows[i] then return {} end
            end
            page = '{"rows":[' .. table.concat(rows, ',') .. '],"hasMore":' .. tostring(index.hasMore) .. '}'
            redis.call('SET', KEYS[1], page, 'EX', ARGV[2])
            return {'fragments', page}
            """);

    private static final byte[] STORE = bytes("""
            local rows = {}
            for i = 3, #KEYS do
                local row = ARGV[i + 3]
                local keep = math.max(tonumber(ARGV[3]), redis.call('TTL', KEYS[i]))
                redis.call('SET', KEYS[i], row, 'EX', keep)
                rows[#rows + 1] = row
            end
            local page = '{"rows":[' .. table.concat(rows, ',') .. '],"hasMore":' .. ARGV[5] .. '}'
            redis.call('SET', KEYS[2], ARGV[4], 'EX', ARGV[2])
            redis.call('SET', KEYS[1], page, 'EX', ARGV[1])
            return 1
            """);

    private static final byte[] RENEW = bytes("""
            for i, key in ipairs(KEYS) do
                local ttl = redis.call('TTL', key)
                local target = tonumber(ARGV[math.min(i, 3)])
                if ttl >= 0 and ttl < target then redis.call('EXPIRE', key, target) end
            end
            return 1
            """);

    record Hit(String source, Page page) {}
    record Members(List<String> ids, boolean hasMore) {}

    Optional<Hit> read(Key key, int pageTtl) throws JsonProcessingException {
        var keys = List.of(key.pageKey(), key.membersKey());
        List<byte[]> result = eval(READ, ReturnType.MULTI, keys, List.of(key.itemPrefix(),
                Integer.toString(pageTtl), Integer.toString(key.size())));
        if (result.isEmpty()) return Optional.empty();
        Page page = json.readValue(new String(result.get(1), StandardCharsets.UTF_8), Page.class);
        if (page.rows().size() > key.size() || page.rows().stream().anyMatch(row -> row.getId() == null)) {
            return Optional.empty();
        }
        return Optional.of(new Hit(new String(result.getFirst(), StandardCharsets.UTF_8), page));
    }

    void store(Key key, Page page, Ttls ttls) throws JsonProcessingException {
        List<String> ids = page.rows().stream().map(row -> row.getId().toString()).toList();
        List<String> args = new ArrayList<>(ttls.arguments());
        args.add(json.writeValueAsString(new Members(ids, page.hasMore())));
        args.add(Boolean.toString(page.hasMore()));
        for (var row : page.rows()) args.add(json.writeValueAsString(row));
        eval(STORE, ReturnType.INTEGER, keys(key, page), args);
    }

    void renew(Key key, Page page, Ttls ttls) {
        eval(RENEW, ReturnType.INTEGER, keys(key, page), ttls.arguments());
    }

    private List<String> keys(Key key, Page page) {
        List<String> keys = new ArrayList<>(page.rows().size() + 2);
        keys.add(key.pageKey());
        keys.add(key.membersKey());
        for (var row : page.rows()) keys.add(key.itemPrefix() + row.getId());
        return keys;
    }

    private <T> T eval(byte[] script, ReturnType type, List<String> keys, List<String> args) {
        byte[][] params = new byte[keys.size() + args.size()][];
        for (int i = 0; i < keys.size(); i++) params[i] = bytes(keys.get(i));
        for (int i = 0; i < args.size(); i++) params[keys.size() + i] = bytes(args.get(i));
        return redis.execute((RedisCallback<T>) c -> c.scriptingCommands().eval(script, type, keys.size(), params));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

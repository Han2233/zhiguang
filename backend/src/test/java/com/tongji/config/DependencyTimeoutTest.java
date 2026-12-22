package com.tongji.config;

import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.counter.service.CounterService;
import com.tongji.search.service.impl.SearchServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class DependencyTimeoutTest {

    @Test
    void applicationYamlBindsRedisAndMysqlTimeouts() throws Exception {
        var sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
        var binder = new Binder(ConfigurationPropertySources.from(sources));
        var redis = binder.bind("spring.data.redis", Bindable.of(RedisProperties.class)).get();
        assertEquals(Duration.ofSeconds(2), redis.getTimeout());
        assertEquals(Duration.ofMillis(1500), redis.getConnectTimeout());

        var hikari = binder.bind("spring.datasource.hikari", Bindable.of(HikariConfig.class)).get();
        assertEquals(4000, hikari.getConnectionTimeout());
        assertEquals(1500, hikari.getValidationTimeout());
        assertEquals("2500", hikari.getDataSourceProperties().getProperty("connectTimeout"));
        assertEquals("10000", hikari.getDataSourceProperties().getProperty("socketTimeout"));
    }

    @Test
    @Timeout(8)
    void elasticsearchSocketThatNeverRepliesBecomesSearchUnavailable() throws Exception {
        // A listening socket accepts TCP handshakes even while no application accepts or replies.
        try (var stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var properties = new EsProperties();
            properties.setUris(List.of("http://127.0.0.1:" + stalled.getLocalPort()));
            properties.setConnectionTimeout(Duration.ofSeconds(1));
            properties.setSocketTimeout(Duration.ofMillis(250));
            var es = new ElasticsearchConfig(properties).elasticsearchClient();
            try (var transport = es._transport()) {
                var counters = mock(CounterService.class);
                var search = new SearchServiceImpl(es, counters);
                long start = System.nanoTime();
                var error = assertThrows(BusinessException.class,
                        () -> search.search("coffee", 10, null, null, 123L));
                var elapsed = Duration.ofNanos(System.nanoTime() - start);
                assertEquals(ErrorCode.SEARCH_UNAVAILABLE, error.getErrorCode());
                assertTrue(elapsed.compareTo(Duration.ofMillis(200)) >= 0,
                        () -> "Unexpected failure before the socket timeout: " + elapsed);
                assertTrue(elapsed.compareTo(Duration.ofSeconds(4)) < 0,
                        () -> "Elasticsearch socket timeout was not applied: " + elapsed);
                verifyNoInteractions(counters);
            }
        }
    }
}

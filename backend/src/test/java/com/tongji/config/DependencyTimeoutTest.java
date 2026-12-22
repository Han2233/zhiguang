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

import io.lettuce.core.ClientOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.tongji.counter.service.OptionalCounterReads;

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
    void mysqlHandshakeHasASeparateDeadlineFromPoolCheckout() throws Exception {
        try (var stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var options = new java.util.Properties();
            options.setProperty("connectTimeout", "800");
            options.setProperty("socketTimeout", "350");
            var driver = java.sql.DriverManager.getDriver("jdbc:mysql://127.0.0.1/");
            var error = assertThrows(java.sql.SQLException.class, () -> driver.connect(
                    "jdbc:mysql://127.0.0.1:" + stalled.getLocalPort() + "/fixture", options));
            Throwable cause = error;
            while (cause.getCause() != null) cause = cause.getCause();
            assertTrue(cause instanceof java.net.SocketTimeoutException, cause.toString());
        }
    }

    @Test
    @Timeout(10)
    void stalledRedisCommandCannotBlockTheNextPage() throws Exception {
        try (var stalled = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(400))
                    .clientOptions(ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2)
                            .pingBeforeActivateConnection(false).build()).build();
            var connections = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration("127.0.0.1", stalled.getLocalPort()), client);
            connections.afterPropertiesSet();
            try {
                var redis = new StringRedisTemplate(connections);
                var reads = new OptionalCounterReads();
                long start = System.nanoTime();
                assertTrue(reads.read(() -> redis.opsForValue().get("fixture")).isEmpty());
                long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
                assertTrue(elapsed >= 300 && elapsed < 4500, () -> "Unexpected delay " + elapsed);
                assertTrue(reads.read(() -> { throw new AssertionError("another Redis call"); }).isEmpty());
            } finally {
                connections.destroy();
            }
        }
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

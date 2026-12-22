package com.tongji.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import lombok.RequiredArgsConstructor;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

@Configuration
@EnableConfigurationProperties(EsProperties.class)
@RequiredArgsConstructor
public class ElasticsearchConfig {

    private final EsProperties props;

    private static int timeoutMs(java.time.Duration value) {
        int millis = Math.toIntExact(value.toMillis());
        if (millis < 1) throw new IllegalArgumentException("Elasticsearch timeout must be positive");
        return millis;
    }

    @Bean
    public ElasticsearchClient elasticsearchClient() {
        BasicCredentialsProvider creds = new BasicCredentialsProvider();

        if (StringUtils.hasText(props.getUsername())) {
            creds.setCredentials(AuthScope.ANY,
                    new UsernamePasswordCredentials(props.getUsername(), props.getPassword()));
        }

        RestClientBuilder builder = RestClient.builder(org.apache.http.HttpHost.create(props.getHost()))
                .setRequestConfigCallback(request -> request
                        .setConnectTimeout(timeoutMs(props.getConnectionTimeout()))
                        .setConnectionRequestTimeout(timeoutMs(props.getConnectionTimeout()))
                        .setSocketTimeout(timeoutMs(props.getSocketTimeout())))
                .setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder
                        .setDefaultCredentialsProvider(creds));

        RestClient restClient = builder.build();
        RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());

        return new ElasticsearchClient(transport);
    }
}
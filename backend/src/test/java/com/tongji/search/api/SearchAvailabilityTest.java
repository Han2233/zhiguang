package com.tongji.search.api;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.tongji.auth.token.JwtService;
import com.tongji.common.web.GlobalExceptionHandler;
import com.tongji.counter.service.CounterService;
import com.tongji.search.service.impl.SearchServiceImpl;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SearchAvailabilityTest {
    private static final String SEARCH = "/api/v1/search?q=java";
    private static final String SUGGEST = "/api/v1/search/suggest?prefix=ja";
    private final ElasticsearchClient es = mock(ElasticsearchClient.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SearchController(
                    new SearchServiceImpl(es, mock(CounterService.class)), mock(JwtService.class)))
            .setControllerAdvice(new GlobalExceptionHandler())
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .build();

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, SUGGEST})
    void completeEmptyResponseIsSuccessful(String endpoint) throws Exception {
        respond(false, 0);
        mvc.perform(get(endpoint)).andExpect(status().isOk()).andExpect(jsonPath("$.items", hasSize(0)));
    }

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, SUGGEST})
    @SuppressWarnings("unchecked")
    void transportFailureIsServiceUnavailable(String endpoint) throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenThrow(new IOException("simulated disconnect"));
        expectUnavailable(endpoint);
    }

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, SUGGEST})
    void timedOutResponseIsServiceUnavailable(String endpoint) throws Exception {
        respond(true, 0);
        expectUnavailable(endpoint);
    }

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, SUGGEST})
    void oneFailedShardIsServiceUnavailable(String endpoint) throws Exception {
        respond(false, 1);
        expectUnavailable(endpoint);
    }

    private void expectUnavailable(String endpoint) throws Exception {
        mvc.perform(get(endpoint)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SEARCH_UNAVAILABLE"));
    }

    @SuppressWarnings("unchecked")
    private void respond(boolean timedOut, int failedShards) throws IOException {
        var response = SearchResponse.<Map>of(r -> r.took(1).timedOut(timedOut)
                .shards(s -> s.total(2).successful(2 - failedShards).failed(failedShards))
                .hits(h -> h.hits(List.of())));
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(response);
    }
}

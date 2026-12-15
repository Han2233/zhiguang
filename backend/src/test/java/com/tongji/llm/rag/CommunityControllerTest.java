package com.tongji.llm.rag;

import com.tongji.auth.token.JwtService;
import com.tongji.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CommunityControllerTest {
    private final CommunityAssistant service = mock(CommunityAssistant.class);
    private final JwtService tokens = mock(JwtService.class);
    private final Jwt principal = mock(Jwt.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CommunityAssistantController(tokens, service))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    private static final String ANSWERS = "/api/v1/assistant/answers";
    private static final String CHECK = "/api/v1/assistant/check";
    private static final String RESTORE = "/api/v1/assistant/restore";
    private static final String SHA = "a".repeat(64);
    private static final String SOURCE = "{\"postId\":\"390160067753807872\",\"version\":\"" + SHA
            + "\",\"contentSha256\":\"" + SHA + "\"}";
    private static final String ID = "8b0e3fc1-ff6b-463d-9274-f43028ee3384";

    @BeforeEach
    void login() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(principal, ""));
        when(tokens.extractTokenType(principal)).thenReturn("access");
        when(tokens.extractUserId(principal)).thenReturn(37L);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"question\":\"q\",\"overviewPostIds\":[\"1\"]}",
            "{\"question\":\"q\",\"overviewPostIds\":[\"1\",\"1\"]}",
            "{\"question\":\"q\",\"overviewPostIds\":[\"1\",\"2\"],\"postIds\":[\"1\"]}",
            "{\"question\":\"q\",\"overviewPostIds\":[\"1\",\"2\"],\"contextId\":\"" + ID + "\"}",
            "{", "{}", "{\"question\":\" \"}",
            "{\"question\":\"q\",\"postIds\":[]}",
            "{\"question\":\"q\",\"postIds\":[\"1\",\"2\",\"3\",\"4\",\"5\",\"6\"]}",
            "{\"question\":\"q\",\"postIds\":[\"9999999999999999999\"]}",
            "{\"question\":\"q\",\"postIds\":[\"1\",\"1\"]}",
            "{\"question\":\"q\",\"postIds\":[null]}",
            "{\"question\":\"q\",\"postIds\":[\"https://example.invalid\"]}",
            "{\"question\":\"q\",\"postIds\":[\"1\"],\"contextId\":\"" + ID + "\"}"
    })
    void refusesAmbiguousOrMalformedScope(String body) throws Exception {
        mvc.perform(post(ANSWERS).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void rejectsRefreshCredentialsAndOversizedInput() throws Exception {
        mvc.perform(post(ANSWERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + "字".repeat(401) + "\"}"))
                .andExpect(status().isBadRequest());
        when(tokens.extractTokenType(principal)).thenReturn("refresh");
        mvc.perform(post(CHECK).contentType(MediaType.APPLICATION_JSON).content("{\"contextId\":\"" + ID + "\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void sseAndValidationUseTheAuthenticatedIdentity() throws Exception {
        when(service.answer(37L, "q", List.of(390160067753807872L), null, false)).thenReturn(Flux.just(
                new CommunityAnswer.Notice("insufficient", "insufficient"), new CommunityAnswer.Done("done", ID)));
        var request = mvc.perform(post(ANSWERS).accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\" q \",\"postIds\":[\"390160067753807872\"]}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("data:{\"type\":\"insufficient\"")))
                .andExpect(content().string(containsString(ID)));
        when(service.valid(37L, ID)).thenReturn(true);
        mvc.perform(post(CHECK).contentType(MediaType.APPLICATION_JSON).content("{\"contextId\":\"" + ID + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(true));
    }

    @Test
    void incrementalTextIsAnOptInOnTheAuthenticatedEndpoint() throws Exception {
        when(service.answer(37L, "q", null, null, true)).thenReturn(Flux.just(
                new CommunityAnswer.Notice("delta", "hello"), new CommunityAnswer.Notice("discard", null),
                new CommunityAnswer.Notice("insufficient", "insufficient"), new CommunityAnswer.Done("done", ID)));
        var result = mvc.perform(post(ANSWERS + "?streamText=true").accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"q\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(content().string(containsString("data:{\"type\":\"delta\",\"text\":\"hello\"}")))
                .andExpect(content().string(containsString("data:{\"type\":\"discard\"")));
    }
    @Test
    void restoresOnlyForAnAccessTokenAndPassesExactReferencesAndQuestions() throws Exception {
        var source = new CommunityAssistant.SavedSource(390160067753807872L, SHA, SHA);
        for (boolean available : List.of(true, false)) {
            when(service.restore(37L, List.of(source), List.of("第一问")))
                    .thenReturn(available ? Mono.just(ID) : Mono.empty());
            var request = mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sources\":[" + SOURCE + "],\"questions\":[\" 第一问 \"]}"))
                    .andExpect(request().asyncStarted()).andReturn();
            var result = mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.valid").value(available));
            if (available) result.andExpect(jsonPath("$.contextId").value(ID));
            else result.andExpect(jsonPath("$.contextId").doesNotExist());
        }
        clearInvocations(service);
        when(tokens.extractTokenType(principal)).thenReturn("refresh");
        mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sources\":[" + SOURCE + "],\"questions\":[\"问题\"]}"))
                .andExpect(status().isBadRequest());
        SecurityContextHolder.clearContext();
        mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sources\":[" + SOURCE + "],\"questions\":[\"问题\"]}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void rejectsEmptyDuplicateOrMalformedSavedScope() throws Exception {
        for (String source : List.of("", "null", SOURCE + "," + SOURCE,
                SOURCE.replace("390160067753807872", "9999999999999999999"), SOURCE.replace(SHA, "invalid"))) {
            mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sources\":[" + source + "],\"questions\":[\"问题\"]}"))
                    .andExpect(status().isBadRequest());
        }
        for (String questions : List.of("", "null", "\" \"", "\"" + "字".repeat(401) + "\"")) {
            mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sources\":[" + SOURCE + "],\"questions\":[" + questions + "]}"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void restoresExplicitGeneralDiscussionWithoutInventingAnArticleScope() throws Exception {
        when(service.restore(37L, List.of(), List.of("幂等是什么意思？"))).thenReturn(Mono.just(ID));
        var result = mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sources":[],"questions":[" 幂等是什么意思？ "],"general":true}
                                """))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true)).andExpect(jsonPath("$.contextId").value(ID));

        mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sources\":[" + SOURCE + "],\"questions\":[\"问题\"],\"general\":true}"))
                .andExpect(status().isBadRequest());
        verify(service).restore(37L, List.of(), List.of("幂等是什么意思？"));
        verifyNoMoreInteractions(service);
    }

    @Test
    void reportsRestoreCapacitySeparatelyFromWithdrawnSources() throws Exception {
        when(service.restore(eq(37L), anyList(), anyList())).thenReturn(Mono.error(new CommunityAssistant.Busy()));
        var result = mvc.perform(post(RESTORE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sources\":[" + SOURCE + "],\"questions\":[\"问题\"]}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("BUSY"));
    }

    @Test
    void explicitOverviewUsesFrozenIdsOnlyAndStopsAtOneHundred() throws Exception {
        var ids = java.util.stream.LongStream.rangeClosed(1, 100).boxed().toList();
        var body = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("question", "总结");
        var scope = body.putArray("overviewPostIds");
        ids.forEach(id -> scope.add(id.toString()));
        when(service.overview(37L, "总结", ids, true)).thenReturn(Flux.just(new CommunityAnswer.Done("done", ID)));
        var request = mvc.perform(post(ANSWERS + "?streamText=true").accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(status().isOk()).andExpect(content().string(containsString(ID)));
        scope.add("101");
        mvc.perform(post(ANSWERS).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest());
        verify(service).overview(37L, "总结", ids, true);
        verifyNoMoreInteractions(service);
    }
}

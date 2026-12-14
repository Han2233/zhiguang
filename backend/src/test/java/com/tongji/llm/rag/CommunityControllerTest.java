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
}

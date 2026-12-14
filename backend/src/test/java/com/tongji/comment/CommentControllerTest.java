package com.tongji.comment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.token.JwtService;
import com.tongji.comment.CommentStore.Comment;
import com.tongji.comment.CommentStore.Page;
import com.tongji.comment.CommentStore.Write;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CommentControllerTest {
    private static final long POST = 388302262587494400L;
    private static final String COMMENTS = "/api/v1/knowposts/" + POST + "/comments";
    private static final String KEY = "12345678-1234-1234-1234-123456789abc";
    private static final String VALID = "{\"requestId\":\"" + KEY + "\",\"body\":\" 谢谢补充 \"}";
    private final CommentStore store = mock(CommentStore.class);
    private final DiscussionSummary discussion = mock(DiscussionSummary.class);
    private final JwtService tokens = mock(JwtService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CommentController(store, discussion, tokens, json))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();

    @AfterEach
    void cleanContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void publicReadsAreAnonymousAndNeverCached() throws Exception {
        when(store.list(POST, null, null, 10, null)).thenReturn(new Page(List.of(), null, 0));
        mvc.perform(get(COMMENTS)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(COMMENTS).param("cursor", "bad")).andExpect(status().isBadRequest());
        mvc.perform(get(COMMENTS).param("limit", "0")).andExpect(status().isBadRequest());
        verify(store).list(POST, null, null, 10, null);
        verifyNoMoreInteractions(store);
    }

    @Test
    void guestSummaryUsesThePublicPostOnlyAndDoesNotStoreResponses() throws Exception {
        when(discussion.summarize(POST)).thenReturn(
                new DiscussionSummary.Result(0, 0, "2026-12-15T00:00:00Z", "empty", List.of()));
        mvc.perform(post(COMMENTS + "/summary")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.mode").value("empty"))
                .andExpect(jsonPath("$.points").isEmpty());
        mvc.perform(post("/api/v1/knowposts/0/comments/summary")).andExpect(status().isBadRequest());
        verify(discussion).summarize(POST);
        verifyNoMoreInteractions(discussion, store, tokens);
    }

    @Test
    void serializesStringIdsAndViewerFlagsInTheWireFormat() throws Exception {
        var root = new Comment("9223372036854775807", "9223372036854775807", null, "1", "作者",
                null, null, true, false, "补充", false, "2026-12-15T00:00:00Z", 0);
        when(store.list(POST, null, null, 10, null)).thenReturn(new Page(List.of(root), null, 1));
        mvc.perform(get(COMMENTS)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("9223372036854775807"))
                .andExpect(jsonPath("$.items[0].rootId").value("9223372036854775807"))
                .andExpect(jsonPath("$.items[0].isAuthor").value(true))
                .andExpect(jsonPath("$.items[0].mine").value(false))
                .andExpect(jsonPath("$.items[0].deleted").value(false))
                .andExpect(jsonPath("$.items[0].replyCount").value(0));
    }

    @Test
    void creationAndDeletionRequireAnAccessCredential() throws Exception {
        mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(VALID)).andExpect(status().isUnauthorized());
        jwt("refresh");
        mvc.perform(delete(COMMENTS + "/2")).andExpect(status().isUnauthorized());
        verifyNoInteractions(store);
    }

    @Test
    void parsesCanonicalIdAndUnicodeTextWithoutAcceptingServerFields() throws Exception {
        jwt("access");
        mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(VALID)).andExpect(status().isOk());
        verify(store).create(POST, 2L, new Write("谢谢补充", null, KEY.replace("-", "")));
        String emoji = "🙂".repeat(500);
        mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(VALID.replace("谢谢补充", emoji)))
                .andExpect(status().isOk());
        verify(store).create(POST, 2L, new Write(emoji, null, KEY.replace("-", "")));
        for (String malformed : List.of(VALID + "{}", VALID.replace("谢谢补充", ""),
                VALID.replace("谢谢补充", emoji + "🙂"),
                VALID.replace("{", "{\"authorId\":3,"),
                VALID.replace("{", "{\"parentId\":5,"),
                VALID.replace("{", "{\"body\":\"重复字段\","))) {
            mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(malformed))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").isNotEmpty());
        }
        mvc.perform(delete(COMMENTS + "/9223372036854775807")).andExpect(status().isNoContent());
        verify(store).delete(POST, Long.MAX_VALUE, 2L);
        verifyNoMoreInteractions(store);
    }

    @Test
    void mentionRequiresABooleanAndCanOnlyBeRetriedWithAnAccessCredential() throws Exception {
        mvc.perform(post(COMMENTS + "/7/retry")).andExpect(status().isUnauthorized());
        jwt("access");
        for (String value : List.of("true", "false")) {
            String body = VALID.replace("{", "{\"askAssistant\":" + value + ",");
            mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(body)).andExpect(status().isOk());
            verify(store).create(POST, 2L, new Write("谢谢补充", null, KEY.replace("-", ""),
                    Boolean.parseBoolean(value)));
        }
        for (String value : List.of("null", "1", "\"true\"")) {
            String body = VALID.replace("{", "{\"askAssistant\":" + value + ",");
            mvc.perform(post(COMMENTS).contentType(APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(COMMENTS + "/7/retry")).andExpect(status().isOk());
        verify(store).retry(POST, 7L, 2L);
        verifyNoMoreInteractions(store);
    }

    private void jwt(String type) {
        Jwt jwt = mock(Jwt.class);
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(jwt, ""));
        when(tokens.extractTokenType(jwt)).thenReturn(type);
        when(tokens.extractUserId(jwt)).thenReturn(2L);
    }
}

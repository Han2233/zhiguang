package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.auth.token.JwtService;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.common.web.GlobalExceptionHandler;
import com.tongji.llm.rag.SavedChatStore.Entry;
import com.tongji.llm.rag.SavedChatStore.Stored;
import com.tongji.llm.rag.SavedChatStore.Write;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SavedChatControllerTest {
    private static final String CHATS = "/api/v1/assistant/chats";
    private static final String ID = "09782345678900000978234567890000";
    private static final String CHAT = CHATS + "/" + ID;
    private static final String POST_ID = "390160067753807872";
    private static final String SHA = "a".repeat(64);
    private static final String DATA = """
            {"kind":"article","articleTitle":"借书","hash":"%s","turns":[
              {"question":"怎么借？","claims":[{"type":"claim","text":"登记书号。","quote":"先登记书号。","line":2,"endLine":2}]}
            ]}
            """.formatted(SHA);
    private static final String BODY = """
            {"data":%s,"postId":"%s"}
            """.formatted(DATA, POST_ID);
    private final PrivateCommentSource comments = mock(PrivateCommentSource.class);
    private final SavedChatStore store = mock(SavedChatStore.class);
    private final JwtService jwt = mock(JwtService.class);
    private final Jwt principal = mock(Jwt.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SavedChatController(jwt, store, json, comments))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @BeforeEach
    void login() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(principal, ""));
        when(jwt.extractTokenType(principal)).thenReturn("access");
        when(jwt.extractUserId(principal)).thenReturn(37L);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void usesAuthenticatedAccountAndKeepsConversationResponsesPrivate() throws Exception {
        Entry entry = new Entry(ID, 123L, 1, "怎么借？", POST_ID, "借书");
        when(store.list(37L)).thenReturn(List.of(entry));
        when(store.find(37L, ID)).thenReturn(new Stored(123L, POST_ID, DATA));
        when(store.put(eq(37L), eq(ID), any())).thenReturn(entry);
        mvc.perform(get(CHATS)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items[0].title").value("怎么借？"))
                .andExpect(jsonPath("$.items[0].data").doesNotExist());
        mvc.perform(get(CHAT)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.turns[0].claims[0].text").value("登记书号。"))
                .andExpect(jsonPath("$.postId").value(POST_ID));
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON)
                        .content(BODY.replace("\"data\"", "\"expectedUpdatedAt\":122,\"data\"")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.updatedAt").value(123));
        verify(store).put(eq(37L), eq(ID), argThat(write -> write.equals(new Write(Long.parseLong(POST_ID),
                "怎么借？", "借书", 1, 122L, parseData()))));
        mvc.perform(delete(CHAT).param("expectedUpdatedAt", "123")).andExpect(status().isNoContent());
        verify(store).delete(37L, ID, 123L);
    }

    @Test
    void onlyAcceptsFocusReferencesAndRevokesSavedRepliesToRemovedComments() throws Exception {
        String focus = """
                "focus":{"kind":"comment","id":"71"},
                """;
        String data = DATA.replace("\"question\"", focus + "\"question\"");
        String request = BODY.replace(DATA, data);
        when(store.find(37L, ID)).thenReturn(new Stored(123L, POST_ID, data));
        when(comments.allVisible(Long.parseLong(POST_ID), java.util.Set.of(71L))).thenReturn(true, true, false, false);
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isOk());
        mvc.perform(get(CHAT)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.turns[0].focus.id").value("71"))
                .andExpect(jsonPath("$.data.turns[0].focus.body").doesNotExist());
        mvc.perform(get(CHAT)).andExpect(status().isGone()).andExpect(jsonPath("$.data").doesNotExist());
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isGone());
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON)
                        .content(request.replace("\"id\":\"71\"", "\"id\":\"71\",\"body\":\"伪造评论\"")))
                .andExpect(status().isBadRequest());
        verify(store, times(1)).put(eq(37L), eq(ID), any());
    }

    @Test
    void savesShortSelectionsWithAnExactLineRange() throws Exception {
        String focus = """
                "focus":{"kind":"selection","quote":"书号","line":2,"endLine":2},
                """;
        String request = BODY.replace("\"question\"", focus + "\"question\"");
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isOk());
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(request.replace("\"endLine\":2", "\"endLine\":3")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(comments);
    }

    @Test
    void rejectsAnonymousAndRefreshCredentialsBeforeStorage() throws Exception {
        when(jwt.extractTokenType(principal)).thenReturn("refresh");
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        SecurityContextHolder.clearContext();
        mvc.perform(get(CHATS)).andExpect(status().isUnauthorized());
        verifyNoInteractions(store);
    }

    @Test
    void rejectsMalformedIncompleteOrOverlongSnapshotsBeforeStorage() throws Exception {
        for (String body : List.of("", "{", BODY + "{}", BODY.replace("怎么借？", "字".repeat(401)),
                BODY.replace("\"data\"", "\"owner\":38,\"data\""),
                BODY.replace("\"question\"", "\"pendingText\":\"半句话\",\"question\""),
                BODY.replace("\"articleTitle\"", "\"accessToken\":\"token\",\"articleTitle\""),
                BODY.replace("登记书号。", " "), BODY.replace("\"line\":2", "\"line\":3"),
                BODY.replace("\"hash\"", "\"hash\":\"bad\",\"hash\""))) {
            mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(" ".repeat(256 * 1024 + 1)))
                .andExpect(status().is(413));
        mvc.perform(delete(CHAT)).andExpect(status().isBadRequest());
        verifyNoInteractions(store);
    }

    @Test
    void savesSearchAnswersOnlyWithMatchingSourceReferences() throws Exception {
        String source = """
                {"postId":"%s","title":"借书","author":"甲","version":"%s","contentSha256":"%s",
                 "quote":"先登记书号。","line":2,"endLine":2}
                """.formatted(POST_ID, SHA, SHA);
        String searchBody = """
                {"data":{"kind":"search","selected":[],"turns":[
                  {"question":"怎么借？","claims":[{"text":"登记书号。","citations":[%s]}],"sources":[%s]}
                ]}}
                """;
        when(store.put(eq(37L), eq(ID), any())).thenReturn(new Entry(ID, 123L, 1, "怎么借？", null, null));
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(searchBody.formatted(source, source)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.postId").doesNotExist());
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON)
                        .content(searchBody.formatted(source.replace(POST_ID, "2"), source)))
                .andExpect(status().isBadRequest());
        verify(store, times(1)).put(eq(37L), eq(ID), any());
    }

    @Test
    void savesExplanationsWithoutFakeClaimsAndKeepsTheirSourceScope() throws Exception {
        String explanation = """
                {"question":"为什么？","claims":[],"explanation":"第一次归还后只需提示已归还。"}
                """;
        String articleBody = """
                {"postId":"%s","data":{"kind":"article","hash":"%s","turns":[%s]}}
                """.formatted(POST_ID, SHA, explanation);
        String search = """
                {"data":{"kind":"search","selected":%s,"turns":[%s]}}
                """;
        String general = explanation.strip().replace("\"claims\"", "\"sources\":[],\"claims\"");
        String source = """
                {"postId":"%s","title":"借书","author":"甲","version":"%s","contentSha256":"%s",
                 "quote":"先登记书号。","line":2,"endLine":2}
                """.formatted(POST_ID, SHA, SHA).strip();
        String sourced = general.replace("\"sources\":[]", "\"sources\":[" + source + "]");
        String insufficient = """
                {"question":"原文有说吗？","claims":[],"insufficient":"没有找到对应原文。","sources":[]}
                """;
        when(store.put(eq(37L), eq(ID), any())).thenReturn(new Entry(ID, 123L, 1, "为什么？", null, null));
        for (String valid : List.of(articleBody, search.formatted("[]", general + "," + insufficient),
                search.formatted("[]", sourced))) {
            mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(valid))
                    .andExpect(status().isOk());
        }
        for (String invalid : List.of(articleBody.replace("\"explanation\"", "\"insufficient\":\"无\",\"explanation\""),
                articleBody.replace("第一次归还后只需提示已归还。", " "),
                articleBody.replace("第一次归还后只需提示已归还。", "字".repeat(401)),
                BODY.replace("\"claims\"", "\"explanation\":\"说明\",\"claims\""),
                search.formatted("[{\"id\":\"" + POST_ID + "\",\"title\":\"借书\"}]", general),
                search.formatted("[]", general + "," + sourced),
                search.formatted("[]", sourced + "," + general))) {
            mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verify(store, times(3)).put(eq(37L), eq(ID), any());
    }

    @Test
    void storageConflictsAndMissingRecordsReturnExpectedStatuses() throws Exception {
        when(store.find(37L, ID)).thenThrow(new SavedChatStore.Problem(org.springframework.http.HttpStatus.NOT_FOUND, "missing"));
        when(store.put(eq(37L), eq(ID), any())).thenThrow(new SavedChatStore.Problem(org.springframework.http.HttpStatus.CONFLICT, "conflict"));
        mvc.perform(get(CHAT)).andExpect(status().isNotFound());
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isConflict())
                .andExpect(content().string(containsString("conflict")));
    }

    private com.fasterxml.jackson.databind.JsonNode parseData() {
        try {
            return json.readTree(DATA);
        } catch (java.io.IOException impossible) {
            throw new AssertionError(impossible);
        }
    }

    @Test
    void largeFollowupsCanReuseFirstScopeButCannotCiteOtherDocuments() throws Exception {
        var root = json.createObjectNode();
        var data = root.putObject("data").put("kind", "search");
        data.putArray("selected");
        var turns = data.putArray("turns");
        var first = turns.addObject().put("question", "总结");
        var sources = first.putArray("sources");
        for (int i = 1; i <= 100; i++) {
            sources.addObject().put("postId", String.valueOf(i)).put("title", "旅行" + i).put("author", "作者")
                    .put("version", SHA).put("contentSha256", SHA).put("quote", "周末").put("line", 1).put("endLine", 1);
        }
        for (var turn : List.of(first, turns.addObject().put("question", "周六呢"), turns.addObject().put("question", "周日呢"))) {
            turn.putArray("claims").addObject().put("text", "周末可以").putArray("citations").add(sources.get(99).<JsonNode>deepCopy());
        }
        when(store.put(eq(37L), eq(ID), any())).thenReturn(new Entry(ID, 123L, 3, "总结", null, null));
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(root.toString())).andExpect(status().isOk());
        first.remove("sources");
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(root.toString())).andExpect(status().isBadRequest());
        first.set("sources", sources);
        ((ObjectNode) turns.at("/2/claims/0/citations/0")).put("postId", "101");
        mvc.perform(put(CHAT).contentType(MediaType.APPLICATION_JSON).content(root.toString())).andExpect(status().isBadRequest());
        verify(store).put(eq(37L), eq(ID), any());
        verifyNoMoreInteractions(store);
    }
}

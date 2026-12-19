package com.tongji.knowpost.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.llm.rag.RagQueryService;
import com.tongji.llm.rag.ReadingEvent;
import com.tongji.llm.rag.ReadingFocus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import java.util.List;

@RestController
@RequestMapping("/api/v1/knowposts")
@Validated
@RequiredArgsConstructor
public class KnowPostRagController {

    private final RagIndexService indexService;
    private final RagQueryService ragQueryService;

    public record ReadingRequest(@NotBlank @Size(max = 400) String question,
                                 @NotBlank @Pattern(regexp = "(?i)[a-f0-9]{64}") String contentSha256,
                                 @Size(max = 32) List<@NotBlank @Size(max = 400) String> previousQuestions,
                                 JsonNode focus,
                                 @Size(max = 32) List<@NotNull @Size(max = 1050) String> previousAnswers) {
        public ReadingRequest(String question, String contentSha256, List<String> previousQuestions, JsonNode focus) {
            this(question, contentSha256, previousQuestions, focus, null);
        }
    }

    @PostMapping(value = "/{id}/qa/answer", produces = MediaType.TEXT_EVENT_STREAM_VALUE,
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Flux<ReadingEvent> answer(@PathVariable("id") long id, @Valid @RequestBody ReadingRequest body,
                                     @RequestParam(name = "streamText", defaultValue = "false") boolean streamText) {
        return forReader(ragQueryService.answerForReader(id, body.question(), body.contentSha256(), streamText,
                body.previousQuestions() == null ? List.of() : body.previousQuestions(), ReadingFocus.parse(body.focus()),
                body.previousAnswers()));
    }

    /**
     * 单篇知文 RAG 问答（WebFlux + Flux 流式输出）。
     * 示例：GET /api/v1/knowposts/{id}/qa/stream?question=...&topK=5&maxTokens=1024
     */
    @GetMapping(value = "/{id}/qa/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> qaStream(@PathVariable("id") long id,
                                 @RequestParam(value = "question", required = false) String question,
                                 @RequestParam(value = "topK", defaultValue = "5") int topK,
                                 @RequestParam(value = "maxTokens", defaultValue = "1024") int maxTokens) {
        return forReader(ragQueryService.streamAnswerFlux(id, question, topK, maxTokens));
    }

    // Capture the authenticated account on the MVC request thread, before switching schedulers.
    // Both reader endpoints share a limit; the question, headers and article ID cannot pick the owner.
    private static <T> Flux<T> forReader(Flux<T> response) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) return response;
        long owner = Long.parseLong(jwt.getSubject());
        return response.contextWrite(context -> context.put(RagQueryService.READER_OWNER, owner));
    }

    /**
     * 手动触发单篇索引重建（返回重建的切片数）。
     */
    @PostMapping("/{id}/rag/reindex")
    public int reindex(@PathVariable("id") long id) {
        return indexService.reindexSinglePost(id);
    }
}

package com.tongji.llm.rag;

import com.tongji.auth.token.JwtService;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.llm.rag.CommunityAssistant.SavedSource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/** All assistant endpoints use the application's authenticated default security policy. */
@RestController
@RequestMapping("/api/v1/assistant")
@RequiredArgsConstructor
public class CommunityAssistantController {
    private static final String CONTEXT = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String POST_ID = "[1-9][0-9]{0,18}";
    private static final String SHA256 = "[a-fA-F0-9]{64}";
    private final JwtService jwtService;
    private final CommunityAssistant assistant;

    public record Ask(@NotBlank @Size(max = 400) String question,
                      @Size(min = 1, max = 5) List<@NotBlank @Pattern(regexp = POST_ID) String> postIds,
                      @Pattern(regexp = CONTEXT) String contextId,
                      @Size(min = 2, max = 100) List<@NotBlank @Pattern(regexp = POST_ID) String> overviewPostIds) {}
    public record Check(@NotBlank @Pattern(regexp = CONTEXT) String contextId) {}
    public record RestoreSource(@NotBlank @Pattern(regexp = POST_ID) String postId,
                                @NotBlank @Pattern(regexp = SHA256) String version,
                                @NotBlank @Pattern(regexp = SHA256) String contentSha256) {}
    public record Restore(@NotNull @Size(max = 100) List<@NotNull @Valid RestoreSource> sources,
                          @NotNull @Size(min = 1, max = DialogueMemory.LIMIT) List<@NotBlank @Size(max = 400) String> questions,
                          Boolean general,
                          @Size(max = DialogueMemory.LIMIT) List<@NotNull @Size(max = 1050) String> previousAnswers) {
        public Restore(List<RestoreSource> sources, List<String> questions, Boolean general) {
            this(sources, questions, general, null);
        }
    }

    @PostMapping(value = "/answers", produces = MediaType.TEXT_EVENT_STREAM_VALUE, consumes = MediaType.APPLICATION_JSON_VALUE)
    public Flux<CommunityAnswer> answer(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Ask request,
                                        @RequestParam(name = "streamText", defaultValue = "false") boolean streamText) {
        long owner = owner(jwt);
        List<Long> ids = null;
        boolean overview = request.overviewPostIds() != null;
        if (overview && request.postIds() != null) throw invalid();
        var scope = overview ? request.overviewPostIds() : request.postIds();
        if (scope != null) {
            if (request.contextId() != null) throw invalid();
            try {
                ids = scope.stream().map(Long::parseLong).distinct().toList();
            } catch (NumberFormatException outOfRange) {
                throw invalid();
            }
            if (ids.size() != scope.size()) throw invalid();
        }
        if (overview) return assistant.overview(owner, request.question().strip(), ids, streamText);
        return assistant.answer(owner, request.question().strip(), ids, request.contextId(), streamText);
    }

    @PostMapping("/check")
    public Map<String, Boolean> check(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Check request) {
        return Map.of("valid", assistant.valid(owner(jwt), request.contextId()));
    }

    @PostMapping(value = "/restore", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> restore(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Restore request) {
        long owner = owner(jwt);
        if (request.sources().isEmpty() != Boolean.TRUE.equals(request.general())) throw invalid();
        List<SavedSource> sources;
        try {
            sources = request.sources().stream().map(source -> new SavedSource(
                    Long.parseLong(source.postId()), source.version(), source.contentSha256())).toList();
        } catch (NumberFormatException outOfRange) {
            throw invalid();
        }
        if (sources.stream().map(SavedSource::postId).distinct().count() != sources.size()) throw invalid();

        var questions = request.questions().stream().map(String::strip).toList();
        var restored = request.previousAnswers() == null ? assistant.restore(owner, sources, questions)
                : assistant.restore(owner, sources, questions, request.previousAnswers());
        return restored
                .<Map<String, Object>>map(id -> Map.of("valid", true, "contextId", id))
                .defaultIfEmpty(Map.of("valid", false));
    }

    @ExceptionHandler(CommunityAssistant.Busy.class)
    public ResponseEntity<Map<String, String>> restoreBusy() {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("code", "BUSY"));
    }

    private long owner(Jwt jwt) {
        if (jwt == null || !"access".equals(jwtService.extractTokenType(jwt))) throw invalid();
        return jwtService.extractUserId(jwt);
    }

    private BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "请检查提问范围或重新登录");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Void> malformedBody() {
        return ResponseEntity.badRequest().build();
    }
}

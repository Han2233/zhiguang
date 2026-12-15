package com.tongji.llm.rag;

import com.tongji.auth.token.JwtService;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.llm.rag.CommunityAssistant.SavedSource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
                      @Pattern(regexp = CONTEXT) String contextId) {}
    public record Check(@NotBlank @Pattern(regexp = CONTEXT) String contextId) {}
    public record Study(@NotBlank @Pattern(regexp = "JAVA|CSS|BREAKFAST") String track,
                        @NotNull Boolean advanced, @NotNull @Min(1) @Max(2) Integer days,
                        @Size(max = 120) String goal) {}
    public record RestoreSource(@NotBlank @Pattern(regexp = POST_ID) String postId,
                                @NotBlank @Pattern(regexp = SHA256) String version,
                                @NotBlank @Pattern(regexp = SHA256) String contentSha256) {}
    public record Restore(@NotNull @Size(max = 5) List<@NotNull @Valid RestoreSource> sources,
                          @NotNull @Size(min = 1, max = 8) List<@NotBlank @Size(max = 400) String> questions,
                          Boolean general) {}

    @PostMapping(value = "/answers", produces = MediaType.TEXT_EVENT_STREAM_VALUE, consumes = MediaType.APPLICATION_JSON_VALUE)
    public Flux<CommunityAnswer> answer(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Ask request,
                                        @RequestParam(name = "streamText", defaultValue = "false") boolean streamText) {
        long owner = owner(jwt);
        List<Long> ids = null;
        if (request.postIds() != null) {
            if (request.contextId() != null) throw invalid();
            try {
                ids = request.postIds().stream().map(Long::parseLong).distinct().toList();
            } catch (NumberFormatException outOfRange) {
                throw invalid();
            }
            if (ids.size() != request.postIds().size()) throw invalid();
        }
        return assistant.answer(owner, request.question().strip(), ids, request.contextId(), streamText);
    }

    @PostMapping("/check")
    public Map<String, Boolean> check(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Check request) {
        return Map.of("valid", assistant.valid(owner(jwt), request.contextId()));
    }

    @PostMapping(value = "/learning-plan", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<CommunityAssistant.Plan>> plan(@AuthenticationPrincipal Jwt jwt,
                                                             @Valid @RequestBody Study request) {
        return assistant.plan(owner(jwt), LearningTrack.valueOf(request.track()), request.advanced(),
                        request.days(), request.goal() == null ? "" : request.goal().strip())
                .map(ResponseEntity::ok)
                .defaultIfEmpty(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build())
                .onErrorResume(CommunityLibrary.SourceChanged.class, e ->
                        Mono.just(ResponseEntity.status(HttpStatus.CONFLICT).build()))
                .onErrorResume(java.util.concurrent.TimeoutException.class, e ->
                        Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()));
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

        return assistant.restore(owner, sources, request.questions().stream().map(String::strip).toList())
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

package com.tongji.llm.rag;

import com.tongji.auth.token.JwtService;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/** Both endpoints use the application's authenticated default security policy. */
@RestController
@RequestMapping("/api/v1/assistant")
@RequiredArgsConstructor
public class CommunityAssistantController {
    private static final String CONTEXT = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private final JwtService jwtService;
    private final CommunityAssistant assistant;

    public record Ask(@NotBlank @Size(max = 400) String question,
                      @Size(min = 1, max = 5) List<@NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}") String> postIds,
                      @Pattern(regexp = CONTEXT) String contextId) {}
    public record Check(@NotBlank @Pattern(regexp = CONTEXT) String contextId) {}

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

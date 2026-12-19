package com.tongji.knowpost.api;

import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.knowpost.api.dto.DescriptionSuggestRequest;
import com.tongji.knowpost.api.dto.DescriptionSuggestResponse;
import com.tongji.llm.service.KnowPostDescriptionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(path = "/api/v1/knowposts", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
public class KnowPostAiController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiDispatch dispatch;

    private final KnowPostDescriptionService descriptionService;

    /**
     * 生成不超过 50 字的知文描述。
     * 需要鉴权（默认策略），防止匿名滥用。
     */
    @PostMapping(path = "/description/suggest", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DescriptionSuggestResponse suggest(@Valid @RequestBody DescriptionSuggestRequest req) {
        String desc = dispatch == null ? descriptionService.generateDescription(req.content())
                : dispatch.blocking(AiDispatch.Lane.WRITING, AiDispatch.account(),
                        () -> descriptionService.generateDescription(req.content()));
        return new DescriptionSuggestResponse(desc);
    }

    @ExceptionHandler(AiDispatch.Busy.class)
    public org.springframework.http.ResponseEntity<java.util.Map<String, String>> busy(AiDispatch.Busy failure) {
        return org.springframework.http.ResponseEntity.status(429)
                .body(java.util.Map.of("code", "BUSY", "message", failure.getMessage()));
    }
}
package com.tongji.llm.observe;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import java.time.Instant;

final class ModelAttempt {
    private final int seq;
    private final String phase;
    private final String route;
    private final AiPricing.Rate rate;
    private final long start = System.nanoTime();
    private Long first;
    private Long duration;
    private String result;
    private Integer input, cached, output;

    ModelAttempt(int seq, String phase, String route, String model, AiPricing pricing) {
        this.seq = seq;
        this.phase = phase;
        this.route = route;
        this.rate = pricing.rate(model, Instant.now());
    }

    synchronized void observe(ChatResponse response) {
        if (response == null) return;
        try {
            sample(response);
        } catch (RuntimeException ignored) {
            // A malformed or unsupported metadata shape cannot interrupt delivery.
        }
    }

    private void sample(ChatResponse response) {
        if (first == null && response.getResult() != null && response.getResult().getOutput() != null) {
            var text = response.getResult().getOutput().getText();
            if (text != null && !text.isBlank()) first = AiTrace.millis(System.nanoTime() - start);
        }
        // Streaming usage is cumulative. Do not add chunks or use Spring AI's empty zero default.
        var metadata = response.getMetadata();
        if (metadata == null || metadata.getUsage() == null
                || !(metadata.getUsage().getNativeUsage() instanceof DeepSeekApi.Usage usage)) return;
        if (usage.promptTokens() == null || usage.completionTokens() == null) return;
        input = usage.promptTokens();
        output = usage.completionTokens();
        cached = usage.promptTokensDetails() == null ? null : usage.promptTokensDetails().cachedTokens();
    }

    synchronized void end(String code) {
        if (result != null) return;
        result = code;
        duration = AiTrace.millis(System.nanoTime() - start);
    }

    synchronized AiTrace.Call snapshot(long now) {
        return new AiTrace.Call(seq, phase, route, duration == null ? AiTrace.millis(now - start) : duration,
                first, result == null ? "interrupted" : result, input, cached, output,
                rate == null ? null : rate.estimate(input, cached, output), rate == null ? "unknown" : rate.name());
    }
}

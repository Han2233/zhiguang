package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;

import java.util.List;

@RequiredArgsConstructor
final class ReadingClaims {
    private final ObjectMapper json;
    private final List<ReadingPassage> passages;

    Flux<ReadingEvent> decode(Flux<String> tokens, boolean streamText) {
        return decode(tokens, streamText, false);
    }

    Flux<ReadingEvent> decode(Flux<String> tokens, boolean streamText, boolean allowExplanation) {
        return Flux.defer(() -> new ClaimLines<>(json, this::verify, ReadingEvent::message, allowExplanation)
                .decode(tokens, streamText, "这篇文章没提到这个细节，我还没法从原文确认。",
                        () -> Flux.error(new IllegalStateException("No verifiable citation"))));
    }

    private ReadingEvent verify(JsonNode row) {
        JsonNode block = row.path("block");
        if (!block.isIntegralNumber() || !block.canConvertToInt() || !row.path("quote").isTextual()) return null;
        int id = block.intValue();
        if (id < 1 || id > passages.size()) return null;
        return passages.get(id - 1).cite(row.get("text").textValue(), row.get("quote").textValue());
    }
}

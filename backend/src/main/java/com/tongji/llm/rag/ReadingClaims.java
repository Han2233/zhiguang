package com.tongji.llm.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** One decoder per subscription. Only complete, checked rows reach the browser. */
@RequiredArgsConstructor
final class ReadingClaims {
    private final ObjectMapper json;
    private final List<ReadingPassage> passages;
    private final StringBuilder buffer = new StringBuilder();
    private final Set<String> emitted = new HashSet<>();
    private boolean declined;

    Flux<ReadingEvent> decode(Flux<String> deltas) {
        return deltas.concatWithValues("\n")
                .concatMapIterable(this::accept)
                .take(3)
                .switchIfEmpty(Flux.defer(() -> declined
                        ? Flux.just(ReadingEvent.message("insufficient", "这篇文章没有给出足够的依据。"))
                        : Flux.error(new IllegalStateException("No verifiable citation"))));
    }

    private List<ReadingEvent> accept(String delta) {
        if (delta.length() + buffer.length() > 16_384) throw new IllegalStateException("Oversized response");
        buffer.append(delta);
        var events = new ArrayList<ReadingEvent>();
        int newline;
        while ((newline = buffer.indexOf("\n")) >= 0) {
            String line = buffer.substring(0, newline).strip();
            buffer.delete(0, newline + 1);
            if (line.isBlank() || declined) continue;
            try {
                JsonNode claim = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(line);
                if (claim.path("insufficient").isBoolean() && claim.path("insufficient").booleanValue()) {
                    declined = true;
                    continue;
                }
                JsonNode block = claim.path("block");
                if (!block.isIntegralNumber() || !block.canConvertToInt()
                        || !claim.path("text").isTextual() || !claim.path("quote").isTextual()) continue;
                int id = block.intValue();
                if (id < 1 || id > passages.size()) continue;
                ReadingEvent event = passages.get(id - 1).cite(claim.get("text").textValue(),
                        claim.get("quote").textValue());
                if (event != null && emitted.add(event.text())) events.add(event);
            } catch (JsonProcessingException ignored) {
                // Drop a malformed line. Never surface raw model output or decoder exceptions.
            }
        }
        return events;
    }
}

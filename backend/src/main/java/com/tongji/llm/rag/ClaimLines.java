package com.tongji.llm.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.tongji.llm.observe.AiTrace;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One model JSON line at a time. Never send a citation or JSON syntax as live text. */
final class ClaimLines<T> {
    private static final int MAX_LINE = 16_384;
    private static final int MAX_TEXT = 400;
    private static final Pattern TEXT = Pattern.compile(
            "\\A\\s*\\{\\s*(?:\"block\"\\s*:\\s*[0-9]+\\s*,\\s*)?\"text\"\\s*:\\s*\"");
    private static final Pattern EXPLANATION = Pattern.compile("\\A\\s*\\{\\s*\"explanation\"\\s*:\\s*\"");

    private final ObjectReader rows;
    private final ObjectReader strings;
    private final Function<JsonNode, T> verify;
    private final BiFunction<String, String, T> notice;
    private final Set<String> emitted = new HashSet<>();
    private final StringBuilder line = new StringBuilder();
    private int offset;
    private int sent;
    private boolean textEnded;
    private boolean declined;
    private boolean explained;
    private final boolean allowExplanation;

    ClaimLines(ObjectMapper mapper, Function<JsonNode, T> verify, BiFunction<String, String, T> notice) {
        this(mapper, verify, notice, false);
    }

    ClaimLines(ObjectMapper mapper, Function<JsonNode, T> verify, BiFunction<String, String, T> notice,
               boolean allowExplanation) {
        this.allowExplanation = allowExplanation;
        this.rows = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.strings = mapper.readerFor(String.class);
        this.verify = verify;
        this.notice = notice;
    }

    static Flux<String> modelFrames(Flux<String> tokens, boolean streamText) {
        // A fresh source check precedes every outbound frame. Combine nearby model chunks so
        // a burst of small tokens does not queue a database round trip per character.
        return streamText
                ? tokens.bufferTimeout(48, Duration.ofMillis(125), true).map(batch -> String.join("", batch))
                : tokens;
    }

    Flux<T> decode(Flux<String> chunks, boolean streamText, String refusal, Supplier<Flux<T>> fallback) {
        return Flux.deferContextual(ctx -> {
                    var batches = chunks.concatWithValues("\n").map(chunk -> accept(chunk, streamText));
                    if (!AiTrace.from(ctx).governed()) return batches.takeUntil(ignored -> finished());
                    // The provider often sends usage just after the third JSON line. Forward the
                    // validated batch immediately, ignore additional text, and bound the tail.
                    var stop = Sinks.empty();
                    return batches.doOnNext(batch -> {
                        if (finished()) stop.tryEmitEmpty();
                    }).takeUntilOther(stop.asMono().then(Mono.delay(Duration.ofMillis(350))));
                })
                .concatMapIterable(batch -> batch)
                .concatWith(Flux.defer(() -> {
                    if (!emitted.isEmpty()) return Flux.empty();
                    return declined ? Flux.just(notice.apply("insufficient", refusal)) : fallback.get();
                }));
    }

    private boolean finished() {
        return declined || explained || emitted.size() == 3;
    }

    private List<T> accept(String chunk, boolean streamText) {
        var events = new ArrayList<T>();
        int start = 0;
        while (start < chunk.length() && !finished()) {
            int newline = chunk.indexOf('\n', start);
            int end = newline < 0 ? chunk.length() : newline;
            if (end - start > MAX_LINE - line.length()) throw new IllegalStateException("Oversized claim");
            line.append(chunk, start, end);
            if (newline < 0) {
                if (streamText && !textEnded) preview(events);
                break;
            }
            T claim = complete();
            if (claim != null) events.add(claim);
            else if (sent > 0) events.add(notice.apply("discard", null));
            line.setLength(0);
            offset = sent = 0;
            textEnded = false;
            start = newline + 1;
        }
        return events;
    }

    private T complete() {
        if (line.isEmpty()) return null;
        try {
            JsonNode row = rows.readTree(line.toString().strip());
            if (row == null || !row.isObject()) return null;
            if (row.size() == 1 && row.path("insufficient").isBoolean() && row.path("insufficient").booleanValue()) {
                declined = true;
                return null;
            }
            if (row.has("explanation")) {
                if (!allowExplanation || row.size() != 1 || !emitted.isEmpty()) return null;
                String body = row.get("explanation").textValue();
                if (body == null || body.isBlank() || body.length() > MAX_TEXT || !validUnicode(body)
                        || !AssistantDialogue.validExplanation(body)) return null;
                explained = true;
                emitted.add(body.strip());
                return notice.apply("explanation", body.strip());
            }
            String text = row.path("text").textValue();
            if (text == null || text.isBlank() || text.length() > MAX_TEXT || !validUnicode(text)) return null;
            T claim = verify.apply(row);
            return claim != null && emitted.add(text.strip()) ? claim : null;
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    private void preview(List<T> out) {
        if (offset == 0) {
            var prefix = TEXT.matcher(line);
            if (!prefix.lookingAt()) {
                boolean partialText = prefix.hitEnd();
                prefix = EXPLANATION.matcher(line);
                if (!allowExplanation || !emitted.isEmpty() || !prefix.lookingAt()) {
                    textEnded = !partialText && !prefix.hitEnd();
                    return;
                }
            }
            offset = prefix.end();
        }
        int end = offset;
        while (end < line.length()) {
            char c = line.charAt(end);
            if (c == '"') {
                textEnded = true;
                break;
            }
            int width = c == '\\' ? (end + 1 < line.length() && line.charAt(end + 1) == 'u' ? 6 : 2) : 1;
            if (end + width > line.length()) break; // Escape split across two provider chunks.
            end += width;
        }
        if (end == offset) return;
        try {
            // Decode only complete JSON string fragments. Keep a split surrogate pair together.
            String part = strings.readValue("\"" + line.substring(offset, end) + "\"");
            if (!textEnded && !part.isEmpty() && Character.isHighSurrogate(part.charAt(part.length() - 1))) return;
            if (sent + part.length() > MAX_TEXT || !validUnicode(part)) {
                textEnded = true;
                return;
            }
            if (!part.isEmpty()) out.add(notice.apply("delta", part));
            sent += part.length();
            offset = end;
        } catch (JsonProcessingException malformed) {
            textEnded = true;
        }
    }

    private static boolean validUnicode(String text) {
        return text.codePoints().noneMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE);
    }
}

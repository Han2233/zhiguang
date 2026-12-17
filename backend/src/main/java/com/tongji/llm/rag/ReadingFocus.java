package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

public sealed interface ReadingFocus {
    record Selection(String quote, int line, int endLine) implements ReadingFocus {
        private static final Pattern TRANSFER = Pattern.compile(
                "好处|有什么用|有何作用|意义|原理|用意|举.{0,3}例|打个比方|通俗|说明白一点|怎么理解");

        static boolean asksForExplanation(String question) {
            return !AssistantDialogue.needsSource(question) && TRANSFER.matcher(question).find();
        }

        public Selection {
            if (quote == null || quote.isBlank() || quote.length() > 500 || quote.contains("\r")
                    || quote.codePoints().anyMatch(cp -> cp == 0 || cp >= 0xd800 && cp <= 0xdfff)
                    || line < 1 || endLine < line
                    || endLine - line != quote.chars().filter(c -> c == '\n').count()) throw invalid();
        }

        List<ReadingPassage> passages(String body, String question) {
            var nearby = passages(body);
            if (nearby.isEmpty()) return List.of();
            var result = new ArrayList<>(nearby);
            int remaining = 6_000 - nearby.stream().mapToInt(p -> p.text().length()).sum();
            // A qualification or a correction can be many paragraphs away. Keep the
            // literal selection first and use only spare slots for distant evidence.
            var scorer = CommunityRanker.passageScorer(CommunityRanker.topic(question));
            for (var hit : ReadingRetrieval.facts(body, question + " " + quote, List.of(), 6)) {
                if (result.size() >= 8) break;
                if (hit.text().length() > remaining || scorer.applyAsDouble(hit.text()) <= 0) continue;
                if (result.stream().anyMatch(p -> p.text().contains(hit.text()))) continue;
                result.add(hit);
                remaining -= hit.text().length();
            }
            return List.copyOf(result);
        }

        List<ReadingPassage> passages(String body) {
            String[] lines = body.split("\n", -1);
            if (endLine > lines.length) return List.of();
            String span = String.join("\n", Arrays.asList(lines).subList(line - 1, endLine));
            ReadingPassage match = ReadingPassage.locate(span, quote);
            if (match == null || match.line() != 1 || !match.text().equals(quote)) return List.of();

            List<ReadingPassage> nearby = ReadingPassage.split(body);
            var context = new ArrayList<ReadingPassage>();
            // Keep the exact selection as its own evidence. Add surrounding source in
            // bounded chunks, even when the rest of this article is too long to read.
            context.add(new ReadingPassage(line, quote));
            // A single Markdown line can be much longer than a normal paragraph.
            // Centre a window on the actual occurrence instead of dropping all its neighbours.
            if (span.length() > 1_000) {
                int at = span.indexOf(quote);
                int start = Math.max(0, at - 240);
                int end = Math.min(span.length(), at + quote.length() + 240);
                if (Character.isLowSurrogate(span.charAt(start))) start++;
                if (Character.isHighSurrogate(span.charAt(end - 1))) end--;
                context.add(new ReadingPassage(line, span.substring(start, end)));
            }
            for (int i = 0; i < nearby.size(); i++) {
                ReadingPassage passage = nearby.get(i);
                int last = passage.line() + (int) passage.text().chars().filter(c -> c == '\n').count();
                if (last < line || passage.line() > endLine) continue;
                for (int j = Math.max(0, i - 1); j <= Math.min(nearby.size() - 1, i + 1); j++) {
                    ReadingPassage neighbor = nearby.get(j);
                    if (neighbor.text().length() <= 1_000 && !context.contains(neighbor)) context.add(neighbor);
                    if (context.size() >= 5) return List.copyOf(context);
                }
            }
            return List.copyOf(context);
        }
    }

    record Comment(long id) implements ReadingFocus {
        public Comment {
            if (id <= 0) throw invalid();
        }
    }

    static ReadingFocus parse(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) throw invalid();
        String kind = node.path("kind").textValue();
        if ("selection".equals(kind) && node.size() == 4) {
            JsonNode start = node.path("line");
            JsonNode end = node.path("endLine");
            if (start.isIntegralNumber() && start.canConvertToInt() && end.isIntegralNumber() && end.canConvertToInt()) {
                return new Selection(node.path("quote").textValue(), start.intValue(), end.intValue());
            }
        }
        if ("comment".equals(kind) && node.size() == 2) {
            String id = node.path("id").textValue();
            if (id != null && id.matches("[1-9][0-9]{0,18}")) {
                try {
                    return new Comment(Long.parseLong(id));
                } catch (NumberFormatException overflow) {
                    throw invalid();
                }
            }
        }
        throw invalid();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "划选或评论的请求格式有误。");
    }
}

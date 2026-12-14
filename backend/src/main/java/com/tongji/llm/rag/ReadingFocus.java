package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public sealed interface ReadingFocus {
    record Selection(String quote, int line, int endLine) implements ReadingFocus {
        public Selection {
            if (quote == null || quote.isBlank() || quote.length() > 500 || quote.contains("\r")
                    || quote.codePoints().anyMatch(cp -> cp == 0 || cp >= 0xd800 && cp <= 0xdfff)
                    || line < 1 || endLine < line
                    || endLine - line != quote.chars().filter(c -> c == '\n').count()) throw invalid();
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

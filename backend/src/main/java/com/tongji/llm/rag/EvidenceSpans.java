package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityEvidence.Block;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Build request-local references exclusively from the passages already cleared for this answer. */
final class EvidenceSpans {
    private EvidenceSpans() {}

    private static final int MAX = 200;
    private static final int TARGET = 120;

    static List<ReadingPassage> split(ReadingPassage passage) {
        String text = passage.text();
        if (text.length() <= MAX) return List.of(passage);
        var result = new ArrayList<ReadingPassage>();
        int line = passage.line();
        for (int start = 0; start < text.length();) {
            int end = boundary(text, start);
            result.add(new ReadingPassage(line, text.substring(start, end)));
            for (int i = start; i < end; i++) if (text.charAt(i) == '\n') line++;
            start = end;
        }
        return result;
    }

    // Keep the condition and its exception together when possible. No overlap or
    // inserted text: offsets and line numbers always refer to the original document.
    private static int boundary(String text, int start) {
        if (text.length() - start <= MAX) return text.length();
        int limit = Math.min(start + MAX, text.length() - 36);
        int best = -1;
        for (int i = start + 45; i < limit; i++) {
            if ("。！？；\n".indexOf(text.charAt(i)) < 0) continue;
            if (best < 0 || Math.abs(i + 1 - start - TARGET) < Math.abs(best - start - TARGET)) best = i + 1;
        }
        if (best > 0) return best;
        for (int i = limit - 1; i >= start + 90; i--) {
            if ("，,、： \t".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        int cut = start + TARGET;
        return Character.isHighSurrogate(text.charAt(cut - 1)) ? cut - 1 : cut;
    }

    static CommunityEvidence split(CommunityEvidence evidence) {
        var blocks = new ArrayList<Block>();
        for (var block : evidence.blocks()) {
            for (var part : split(block.passage())) {
                blocks.add(new Block(block.article(), part, block.score(), block.section()));
            }
        }
        return new CommunityEvidence(evidence.previews(), List.copyOf(blocks));
    }

    static int index(JsonNode number, int size) {
        if (!number.isIntegralNumber() || !number.canConvertToInt()) return -1;
        int id = number.intValue();
        return id >= 1 && id <= size ? id - 1 : -1;
    }

    /** A bad reference invalidates the whole claim, including its other references. */
    static List<Source> resolve(JsonNode refs, CommunityEvidence evidence, String text) {
        if (!refs.isArray() || refs.isEmpty() || refs.size() > 3) return List.of();
        var results = new LinkedHashSet<Source>();
        for (JsonNode ref : refs) {
            int idx = index(ref, evidence.blocks().size());
            if (idx < 0) return List.of();
            var block = evidence.blocks().get(idx);
            Source source = block.citation(text, block.passage().text());
            if (source == null || !results.add(source)) return List.of();
        }
        return List.copyOf(results);
    }
}

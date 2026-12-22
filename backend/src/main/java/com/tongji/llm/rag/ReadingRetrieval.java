package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class ReadingRetrieval {
    private static final int WINDOW = 1000;
    private static final int DETAIL_WINDOW = 480;
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s");
    private static final Pattern START = Pattern.compile("开头|开篇|文首|导语|前言|引言|文章一开始");
    private static final Pattern END = Pattern.compile("结尾|文末|最后一|收尾|末尾|尾声");
    private static final Pattern OVERVIEW = Pattern.compile(
            "概述|提炼|归纳|摘要|大意|要点|讲了(?:啥|什么)|说了(?:啥|什么)|"
                    + "(?:[一二三四五几\\d]点|[一二三几\\d]句(?:话)?).{0,5}(?:讲|说|读懂|介绍|复述)|"
                    + "(?:整篇|全文|这篇).{0,12}(?:讲讲|复述|转述|重点|核心|主线)");
    private static final Pattern QUESTION_FRAMING = Pattern.compile(
            "整篇|全文|文章|知文|正文|内容|要点|重点|核心|主题|主要|大意|关键|这篇|文中|里面|一下|"
                    + "作者|分别|一个|哪个|请问|的地方|希望|如果|时候|怎么|想问|附近|问题|朋友|可以|还是|比较|以及|并且");

    record Summary(List<ReadingPassage> passages, boolean partial) {}

    private ReadingRetrieval() {}

    static boolean isSummary(String query) {
        return CommunityRanker.isSummary(query) || OVERVIEW.matcher(query).find();
    }

    // Keep the actual heading, lead and nearby short paragraphs together. Never join
    // non-adjacent spans or insert synthetic text into a block that can become a quote.
    static List<ReadingPassage> windows(String body) {
        var blocks = new ArrayList<ReadingPassage>();
        var offsets = new ArrayList<Integer>();
        ReadingPassage.windows(body, WINDOW, (offset, p) -> {
            int end = offset + p.text().length();
            if (!blocks.isEmpty() && !HEADING.matcher(p.text()).find() && end - offsets.getLast() <= WINDOW) {
                var previous = blocks.getLast();
                blocks.set(blocks.size() - 1, new ReadingPassage(previous.line(), body.substring(offsets.getLast(), end)));
            } else {
                offsets.add(offset);
                blocks.add(p);
            }
        });
        return blocks;
    }

    private static String topic(String query) {
        String topic = QUESTION_FRAMING.matcher(CommunityRanker.topic(query)).replaceAll(" ").strip();
        return topic.isBlank() && !isSummary(query) ? query.strip() : topic;
    }

    static List<ReadingPassage> facts(String body, String query, List<ReadingPassage> vectors, int limit) {
        // Keep the original paragraph scorer as an independent signal. Exact fragments can
        // survive even when an entity has a different spelling from the surrounding text.
        var result = new ArrayList<ReadingPassage>();
        if (body.isBlank()) return List.of();
        var contextual = contextualFacts(body, query, vectors, limit);
        int primary = (2 * limit + 1) / 3;
        for (var p : contextual) include(result, p, primary);
        if (result.size() == limit) return List.copyOf(result);

        // A heading-only first paragraph or a source footer is a poor positional anchor.
        // Use a full boundary window and retain the original line number, even for a mid-line cut.
        if (START.matcher(query).find()) {
            int end = Math.min(WINDOW, body.length());
            if (end > 0 && Character.isHighSurrogate(body.charAt(end - 1))) end--;
            if (end > 0) include(result, new ReadingPassage(1, body.substring(0, end)), limit);
        }
        if (END.matcher(query).find() && !body.isEmpty()) {
            int start = Math.max(0, body.length() - WINDOW);
            if (Character.isLowSurrogate(body.charAt(start))) start++;
            int line = 1;
            for (int i = 0; i < start; i++) if (body.charAt(i) == '\n') line++;
            include(result, new ReadingPassage(line, body.substring(start)), limit);
        }
        var scorer = CommunityRanker.passageScorer(CommunityRanker.topic(query));
        record Hit(ReadingPassage passage, double score) {}
        var literal = new ArrayList<Hit>();
        ReadingPassage.windows(body, WINDOW, (offset, passage) -> {
            double score = scorer.applyAsDouble(passage.text());
            if (score > 0) literal.add(new Hit(passage, score));
        });
        literal.sort(Comparator.comparingDouble(Hit::score).reversed());
        for (var hit : literal) {
            if (result.size() == limit) break;
            include(result, hit.passage(), limit);
        }
        for (var p : contextual) include(result, p, limit);
        return List.copyOf(result);
    }

    static List<ReadingPassage> summaryFallback(String body, String question) {
        var ranked = facts(body, question, List.of(), 6);
        if (!END.matcher(question).find() || body.isBlank()) return ranked;
        var ending = windows(body).getLast();
        var result = new ArrayList<>(EvidenceSpans.split(ending).reversed().stream()
                .filter(passage -> passage.text().codePoints().anyMatch(Character::isLetterOrDigit))
                .limit(1).toList());
        for (var passage : ranked) {
            if (!ending.text().contains(passage.text()) && !passage.text().contains(ending.text())) {
                include(result, passage, 7);
            }
        }
        return result.isEmpty() ? ranked : List.copyOf(result);
    }

    private static List<ReadingPassage> contextualFacts(String body, String query, List<ReadingPassage> vectors, int limit) {
        var blocks = new ArrayList<ReadingPassage>();
        var offsets = new ArrayList<Integer>();
        ReadingPassage.windows(body, DETAIL_WINDOW, (offset, passage) -> {
            blocks.add(passage);
            offsets.add(offset);
        });
        var contexts = new ArrayList<ReadingPassage>();
        for (int i = 0; i < blocks.size(); i++) contexts.add(expand(body, blocks, offsets, i));
        var ranked = ReadingCoverage.rank(blocks, contexts, topic(query), limit * 2);
        var result = new ArrayList<ReadingPassage>();
        // Reserve the majority of the budget for distinct literal constraints. A validated
        // semantic hit can recover paraphrases even when none of the words are shared.
        int v = 0;
        for (int i = 0; i < ranked.size() && result.size() < limit; i++) {
            include(result, contexts.get(ranked.get(i)), limit);
            if (i % 2 == 1 && v < vectors.size()) include(result, vectors.get(v++), limit);
        }
        while (v < vectors.size() && result.size() < limit) include(result, vectors.get(v++), limit);
        return List.copyOf(result);
    }

    private static ReadingPassage expand(String body, List<ReadingPassage> blocks, List<Integer> offsets, int index) {
        int first = index;
        int start = offsets.get(index), end = start + blocks.get(index).text().length();
        if (index + 1 < blocks.size() && !HEADING.matcher(blocks.get(index + 1).text()).find()) {
            end = offsets.get(index + 1) + blocks.get(index + 1).text().length();
        }
        if (index > 0 && !HEADING.matcher(blocks.get(index).text()).find() && end - offsets.get(index - 1) <= WINDOW) {
            first--;
            start = offsets.get(first);
        }
        if (end - start > WINDOW) return blocks.get(index);
        return new ReadingPassage(blocks.get(first).line(), body.substring(start, end));
    }

    private static void include(List<ReadingPassage> result, ReadingPassage candidate, int limit) {
        if (result.size() == limit) return;
        if (result.stream().anyMatch(p -> p.text().contains(candidate.text()))) return;
        result.add(candidate);
    }

    static Summary summary(String body, String query) {
        var blocks = windows(body);
        int limit = 8;
        if (blocks.size() <= limit) return new Summary(blocks, false);
        var picked = new TreeSet<Integer>();
        int last = blocks.size() - 1;
        picked.add(0);
        picked.add(last);
        // Mix targeted evidence with structural coverage. Keep the resulting blocks in reading order.
        for (int i : ReadingCoverage.rank(blocks, blocks, topic(query), 5)) {
            if (picked.size() == 5) break;
            picked.add(i);
        }
        var chapters = new ArrayList<Integer>();
        for (int i = 1; i < last; i++) {
            if (!picked.contains(i) && HEADING.matcher(blocks.get(i).text()).find()) chapters.add(i);
        }
        int slots = Math.min(limit - picked.size(), chapters.size());
        for (int j = 0; j < slots; j++) picked.add(chapters.get((2 * j + 1) * chapters.size() / (2 * slots)));
        // Fill the largest remaining gaps, including in unstructured articles without headings.
        while (picked.size() < limit) {
            int gap = 0, start = 0, previous = 0;
            for (int i : picked) {
                if (i - previous > gap) {
                    gap = i - previous;
                    start = previous;
                }
                previous = i;
            }
            picked.add(start + gap / 2);
        }
        return new Summary(picked.stream().map(blocks::get).toList(), true);
    }
}

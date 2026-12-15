package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class ReadingRetrieval {
    private static final int WINDOW = 1000;
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s");

    private static final Pattern OVERVIEW_WORDS = Pattern.compile(
            "整篇|全文|文章|知文|正文|内容|要点|重点|核心|主题|主要|大意|关键|这篇|文中|里面|一下");

    record Summary(List<ReadingPassage> passages, boolean partial) {}
    private record Match(ReadingPassage passage, double score) {}

    private ReadingRetrieval() {}

    static List<ReadingPassage> windows(String body) {
        var result = new ArrayList<ReadingPassage>();
        for (ReadingPassage passage : ReadingPassage.split(body)) {
            String text = passage.text();
            int line = passage.line();
            for (int start = 0; start < text.length();) {
                int end = Math.min(text.length(), start + WINDOW);
                if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                String piece = text.substring(start, end);
                if (!piece.isBlank()) result.add(new ReadingPassage(line, piece));
                int next = end;
                if (end < text.length()) {
                    // Keep terms spanning a hard window boundary when the vector store is offline.
                    next -= 80;
                    if (Character.isLowSurrogate(text.charAt(next))) next--;
                }
                for (int i = start; i < next; i++) if (text.charAt(i) == '\n') line++;
                start = next;
            }
        }
        return result;
    }

    static List<ReadingPassage> facts(String body, String query, List<ReadingPassage> vectors, int limit) {
        var scorer = CommunityRanker.passageScorer(CommunityRanker.topic(query));
        var lexical = windows(body).stream()
                .map(p -> new Match(p, scorer.applyAsDouble(p.text())))
                .filter(match -> match.score() > 0)
                .sorted(Comparator.comparingDouble(Match::score).reversed())
                .limit(limit).map(Match::passage).toList();
        var result = new ArrayList<ReadingPassage>();
        for (int i = 0; i < Math.max(lexical.size(), vectors.size()) && result.size() < limit; i++) {
            if (i < lexical.size()) include(result, lexical.get(i), limit);
            if (i < vectors.size()) include(result, vectors.get(i), limit);
        }
        return List.copyOf(result);
    }

    private static void include(List<ReadingPassage> result, ReadingPassage candidate, int limit) {
        if (result.size() == limit) return;
        if (result.stream().anyMatch(p -> p.line() == candidate.line()
                && (p.text().contains(candidate.text()) || candidate.text().contains(p.text())))) return;
        result.add(candidate);
    }

    static Summary summary(String body, String query) {
        List<ReadingPassage> windows = windows(body);
        int limit = 8;
        if (windows.size() <= limit) return new Summary(windows, false);
        var chapters = new ArrayList<Integer>();
        chapters.add(0);
        for (int i = 1; i < windows.size(); i++) {
            if (HEADING.matcher(windows.get(i).text()).find()) chapters.add(i);
        }
        // Include the beginning and end of the document. In between, spread evidence across headings
        // when there are enough, and fall back to the original order for unstructured prose.
        var picked = new TreeSet<Integer>();
        picked.add(0);
        picked.add(windows.size() - 1);
        String topic = OVERVIEW_WORDS.matcher(CommunityRanker.topic(query)).replaceAll(" ");
        var scorer = CommunityRanker.passageScorer(topic);
        var relevant = new ArrayList<Integer>();
        double[] scores = new double[windows.size()];
        for (int i = 1; i < windows.size() - 1; i++) {
            scores[i] = scorer.applyAsDouble(windows.get(i).text());
            if (scores[i] > 0) relevant.add(i);
        }
        relevant.sort(Comparator.<Integer>comparingDouble(i -> scores[i]).reversed());
        int topicSlots = Math.min(2, relevant.size());
        picked.addAll(relevant.subList(0, topicSlots));
        int chapterSlots = Math.min(limit - 2 - topicSlots, chapters.size() - 1);
        for (int j = 1; j <= chapterSlots; j++) {
            picked.add(chapters.get(j * (chapters.size() - 1) / chapterSlots));
        }
        for (int j = 1; j < limit - 1 && picked.size() < limit; j++) {
            picked.add(j * (windows.size() - 1) / (limit - 1));
        }
        return new Summary(picked.stream().map(windows::get).toList(), true);
    }
}

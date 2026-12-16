package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Prefer evidence for different conditions instead of returning five mentions of the same name. */
final class ReadingCoverage {
    private static final Pattern WORDS = Pattern.compile("\\p{IsHan}+|[a-z0-9]+");

    private ReadingCoverage() {}

    // Bound the effect of repetition. The heading and neighboring text can help rank a hit,
    // but cannot independently make an unrelated paragraph eligible.
    private record Match(int index, BitSet direct, BitSet repeated, BitSet nearby, double lengthPenalty) {
        double score(double[] weights) {
            double value = 0;
            for (int k = direct.nextSetBit(0); k >= 0; k = direct.nextSetBit(k + 1)) {
                value += weights[k] * (repeated.get(k) ? 1.4 : 1);
            }
            for (int k = nearby.nextSetBit(0); k >= 0; k = nearby.nextSetBit(k + 1)) {
                value += weights[k] * 0.25;
            }
            return value / lengthPenalty;
        }
    }

    static List<Integer> rank(List<ReadingPassage> blocks, List<ReadingPassage> contexts, String question, int count) {
        var terms = new LinkedHashMap<String, Integer>();
        boolean single = question.codePointCount(0, question.length()) == 1;
        scan(question, single, word -> terms.putIfAbsent(word, terms.size()));
        if (terms.isEmpty()) return List.of();

        int[] frequency = new int[terms.size()];
        var matches = new ArrayList<Match>();
        for (int i = 0; i < blocks.size(); i++) {
            String text = blocks.get(i).text();
            var direct = new BitSet();
            var repeated = new BitSet();
            hits(text, single, terms, direct, repeated);
            if (direct.isEmpty()) continue;
            direct.stream().forEach(k -> frequency[k]++);
            var nearby = new BitSet();
            if (blocks != contexts && !contexts.get(i).equals(blocks.get(i))) {
                hits(contexts.get(i).text(), single, terms, nearby, null);
                nearby.andNot(direct);
            }
            matches.add(new Match(i, direct, repeated, nearby, 1 + 0.20 * Math.log1p(text.length() / 100.0)));
        }
        // Use document-local rarity. Trigrams already contribute their two bigrams.
        double[] weights = new double[terms.size()];
        terms.forEach((term, id) -> weights[id] = Math.log1p((double) blocks.size() / (frequency[id] + 1))
                * (term.length() == 3 ? 0.7 : 1.0));
        var picked = new ArrayList<Integer>();
        while (picked.size() < count && !matches.isEmpty()) {
            Match best = null;
            double bestScore = 0;
            for (Match match : matches) {
                double score = match.score(weights);
                if (score > bestScore) {
                    bestScore = score;
                    best = match;
                }
            }
            if (best == null) break;
            picked.add(best.index());
            best.direct().stream().forEach(k -> weights[k] *= 0.5);
            matches.remove(best);
        }
        return List.copyOf(picked);
    }

    private static void hits(String text, boolean single, Map<String, Integer> terms, BitSet hits, BitSet repeated) {
        scan(text, single, word -> {
            Integer id = terms.get(word);
            if (id == null) return;
            if (repeated != null && hits.get(id)) repeated.set(id);
            hits.set(id);
        });
    }

    // Scan once per window, even with a long question. Keep codes and numbers intact.
    private static void scan(String text, boolean single, Consumer<String> visit) {
        String value = text.toLowerCase(Locale.ROOT);
        var words = WORDS.matcher(value);
        while (words.find()) {
            if (value.charAt(words.start()) < 128) {
                visit.accept(words.group());
                continue;
            }
            for (int i = words.start(); i < words.end(); i += Character.charCount(value.codePointAt(i))) {
                int end = i;
                for (int n = 1; n <= 3 && end < words.end(); n++) {
                    end += Character.charCount(value.codePointAt(end));
                    if (n >= 2 || single) visit.accept(value.substring(i, end));
                }
            }
        }
    }
}

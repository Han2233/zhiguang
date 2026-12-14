package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** BM25 for a bounded corpus of public articles supplied by the caller. */
public final class CommunityRanker {
    private static final int MAX_BODY_CHARS = 32_000;
    private static final Pattern TERMS = Pattern.compile("[A-Za-z0-9]+|[\\u4E00-\\u9FFF]+");
    private static final Pattern REFERENCE = Pattern.compile("《([^《》\\r\\n]{5,32})》");
    private static final double K1 = 1.2;
    private static final double B = 0.75;

    private CommunityRanker() {}

    /** metadata combines tags and summary, separated by spaces. */
    public record Entry(long id, String title, String metadata, String body) {}

    private record TermCounts(int length, int[] queryFrequencies) {}
    private record Scored(long id, double score) {}

    public static List<Long> rank(String query, List<Entry> corpus, int limit) {
        if (limit < 1 || corpus.isEmpty()) return List.of();
        Map<String, Integer> queryTerms = new LinkedHashMap<>();
        forEachTerm(query, term -> queryTerms.computeIfAbsent(term, ignored -> queryTerms.size()));
        if (queryTerms.isEmpty()) return List.of();

        int[] documentFrequencies = new int[queryTerms.size()];
        long totalLength = 0;
        var documents = new ArrayList<TermCounts>(corpus.size());
        for (Entry entry : corpus) {
            int[] frequencies = new int[queryTerms.size()];
            Consumer<String> countQueryTerm = term -> {
                Integer index = queryTerms.get(term);
                if (index != null) frequencies[index]++;
            };
            int length = forEachTerm(entry.title(), countQueryTerm)
                    + forEachTerm(entry.metadata(), countQueryTerm)
                    + forEachTerm(bodyPrefix(entry.body()), countQueryTerm);
            for (int term = 0; term < frequencies.length; term++) {
                if (frequencies[term] > 0) documentFrequencies[term]++;
            }
            documents.add(new TermCounts(length, frequencies));
            totalLength += length;
        }
        if (totalLength == 0) return List.of();
        double averageLength = (double) totalLength / corpus.size();
        double[] weights = new double[queryTerms.size()];
        for (int term = 0; term < weights.length; term++) {
            int frequency = documentFrequencies[term];
            weights[term] = Math.log1p((corpus.size() - frequency + 0.5) / (frequency + 0.5));
        }

        var scores = new ArrayList<Scored>();
        for (int doc = 0; doc < documents.size(); doc++) {
            TermCounts stats = documents.get(doc);
            double penalty = K1 * (1 - B + B * stats.length() / averageLength);
            double score = 0;
            for (int term = 0; term < weights.length; term++) {
                int count = stats.queryFrequencies()[term];
                if (count > 0) score += weights[term] * (K1 + 1) * count / (count + penalty);
            }
            if (score > 0) scores.add(new Scored(corpus.get(doc).id(), score));
        }
        return scores.stream().sorted(Comparator.comparingDouble(Scored::score).reversed()
                        .thenComparingLong(Scored::id))
                .limit(limit).map(Scored::id).toList();
    }

    /** Do not fill the last slot with an incidental phrase or a common question word. */
    static List<Long> candidates(String question, List<Entry> corpus) {
        List<Long> top = rank(question, corpus, 3);
        var byId = new HashMap<Long, Entry>();
        for (Entry entry : corpus) byId.put(entry.id(), entry);
        String topic = question.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("是不是|为什么|怎么办|什么|怎么|如何|哪一[个篇]|哪个|怎样|能否|还是", " ");
        var terms = new LinkedHashMap<String, Integer>();
        forEachTerm(topic, word -> terms.putIfAbsent(word, topic.indexOf(word)));
        var selected = new ArrayList<Long>();
        for (Long id : top) {
            Entry entry = byId.get(id);
            var matched = new HashSet<String>();
            forEachTerm(entry.title(), matched::add);
            if (!java.util.Collections.disjoint(matched, terms.keySet())) {
                selected.add(id);
                continue;
            }
            forEachTerm(entry.metadata(), word -> { if (terms.containsKey(word)) matched.add(word); });
            forEachTerm(bodyPrefix(entry.body()), word -> { if (terms.containsKey(word)) matched.add(word); });
            // Adjacent Chinese bigrams share one character. A single three-character phrase
            // is not two independent matches when it is the only overlap in a longer question.
            int firstEnd = Integer.MAX_VALUE;
            for (var term : terms.entrySet()) {
                String word = term.getKey();
                if (!matched.contains(word)) continue;
                if (terms.size() <= 2 || term.getValue() >= firstEnd) {
                    selected.add(id);
                    break;
                }
                firstEnd = Math.min(firstEnd, term.getValue() + word.length());
            }
        }
        Long linked = referenced(selected, corpus);
        if (linked != null) selected.add(linked);
        return selected;
    }

    /** Follow one unique title prefix mentioned by a ranked article, in rank and reading order. */
    public static Long referenced(List<Long> top, List<Entry> corpus) {
        var byId = new HashMap<Long, Entry>();
        for (Entry entry : corpus) byId.put(entry.id(), entry);
        var ranked = new HashSet<>(top);
        for (Long id : top) {
            Entry source = byId.get(id);
            if (source == null || source.body() == null) continue;
            Matcher mentions = REFERENCE.matcher(bodyPrefix(source.body()));
            while (mentions.find()) {
                String title = mentions.group(1).strip();
                if (title.length() < 5) continue;
                Entry unique = uniquePrefix(title, corpus);
                if (unique != null && !ranked.contains(unique.id())) return unique.id();
            }
        }
        return null;
    }

    private static Entry uniquePrefix(String prefix, List<Entry> corpus) {
        Entry match = null;
        for (Entry candidate : corpus) {
            if (candidate.title() != null && candidate.title().startsWith(prefix)) {
                if (match != null) return null;
                match = candidate;
            }
        }
        return match;
    }

    /** Prefer passages that cover more query terms, with a mild penalty for longer passages. */
    public static double scorePassage(String query, String passage) {
        Set<String> uncovered = new HashSet<>();
        forEachTerm(query, uncovered::add);
        if (uncovered.isEmpty()) return 0;
        int before = uncovered.size();
        int length = forEachTerm(bodyPrefix(passage), uncovered::remove);
        return (before - uncovered.size()) / (1.0 + 0.15 * Math.log1p(length / 50.0));
    }

    private static String bodyPrefix(String text) {
        return text == null || text.length() <= MAX_BODY_CHARS ? text : text.substring(0, MAX_BODY_CHARS);
    }

    private static int forEachTerm(String text, Consumer<String> action) {
        if (text == null) return 0;
        Matcher matches = TERMS.matcher(text);
        int count = 0;
        while (matches.find()) {
            int start = matches.start();
            int end = matches.end();
            if (text.charAt(start) >= '\u4E00') {
                for (int i = start; i + 1 < end; i++) {
                    action.accept(text.substring(i, i + 2));
                    count++;
                }
            } else {
                action.accept(matches.group().toLowerCase(java.util.Locale.ROOT));
                count++;
            }
        }
        return count;
    }
}

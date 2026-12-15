package com.tongji.llm.rag;

import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityEvidence.Block;
import com.tongji.llm.rag.CommunityLibrary.Article;

import java.util.*;
import java.util.regex.Pattern;

/** Hierarchical extractive summaries. Only original passages, never generated paraphrases, can be cited. */
final class CommunityOverview {
    static final int BATCH = 4;
    static final int MAX_CHARS = 24_000;
    private static final int PER_ARTICLE = 4_000;
    private static final Pattern CONDITIONS = Pattern.compile(
            "但[是凡]?|然而|除非|仅限|僅限|例外|相反|不适合|不適合|不建议|不建議|只有|前提|如果|需要注意|注意事项|反对|反對|缺点|缺點");

    private CommunityOverview() {}

    record Digest(Source preview, List<Block> excerpts) {}

    static Digest extract(Article original, String query, int count) {
        if (count < 2 || count > 100) throw new IllegalArgumentException("Invalid scope");
        int budget = Math.min(PER_ARTICLE, MAX_CHARS / count);
        // Drop the raw body after this batch. Detached blocks still carry the stable ID and SHA.
        var article = new Article(original.row(), original.pageSha(), "");
        String body = original.body();
        if (body.isBlank()) throw new CommunityLibrary.SourceChanged();
        int window = Math.min(600, budget / 2);
        var score = CommunityRanker.passageScorer(query);
        var best = new PriorityQueue<Block>(Comparator.comparingDouble(Block::score));
        Block exception = null;
        Block late = null;
        int line = 1;
        int maxBlocks = Math.min(10, budget / window);
        // Score the whole article, including late corrections, keeping O(1) candidates per post.
        for (int offset = 0; offset < body.length();) {
            int end = Math.min(offset + window, body.length());
            if (end < body.length()) {
                int boundary = end;
                while (boundary > offset + window / 2 && "。！？\n".indexOf(body.charAt(boundary - 1)) < 0) boundary--;
                if (boundary > offset + window / 2) end = boundary;
                if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
            }
            String text = body.substring(offset, end);
            if (!text.isBlank()) {
                double value = score.applyAsDouble(text) + Math.min(1, text.strip().length() / 60.0) * 0.05;
                Block block = new Block(article, new ReadingPassage(line, text), value);
                if (best.size() < maxBlocks || value > best.element().score()) {
                    best.add(block);
                    if (best.size() > maxBlocks) best.remove();
                }
                if (CONDITIONS.matcher(text).find() && (exception == null || value >= exception.score())) exception = block;
                if (end >= body.length() * .7 && (late == null || value >= late.score())) late = block;
            }
            // Hard cuts in uninterrupted lines can split a name or condition between windows.
            int next = end;
            if (end < body.length() && "。！？\n".indexOf(body.charAt(end - 1)) < 0) {
                next -= 24;
                if (Character.isLowSurrogate(body.charAt(next))) next--;
            }
            for (int i = offset; i < next; i++) if (body.charAt(i) == '\n') line++;
            offset = next;
        }
        if (best.isEmpty()) throw new CommunityLibrary.SourceChanged();
        var ordered = best.stream().sorted(Comparator.comparingDouble(Block::score).reversed()
                .thenComparingInt(b -> b.passage().line())).toList();
        var picked = new LinkedHashSet<Block>();
        picked.add(ordered.getFirst());
        if (exception != null) picked.add(exception);
        if (late != null) picked.add(late);
        picked.addAll(ordered);
        return new Digest(ordered.getFirst().preview(), picked.stream().limit(maxBlocks).toList());
    }

    static CommunityEvidence combine(List<Digest> digests) {
        // Keep every source in the verified context. Identical bodies get one vote in the prompt.
        Set<String> fingerprints = new HashSet<>();
        var materials = new ArrayList<Block>();
        var previews = new ArrayList<Source>();
        for (Digest digest : digests) {
            previews.add(digest.preview());
            if (fingerprints.add(digest.preview().contentSha256())) materials.addAll(digest.excerpts());
        }
        return new CommunityEvidence(List.copyOf(previews), List.copyOf(materials));
    }
}

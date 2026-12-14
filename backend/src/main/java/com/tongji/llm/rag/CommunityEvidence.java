package com.tongji.llm.rag;

import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityLibrary.Article;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Every selected document gets a share of the prompt, including the last one. */
record CommunityEvidence(List<Source> previews, List<Block> blocks) {
    private static final int BUDGET = 8000;
    private static final int WINDOW = 800;
    private static final int MAX_BLOCKS_PER_POST = 24;

    record Block(Article article, ReadingPassage passage, double score) {
        Source preview() {
            String text = passage.text().stripLeading();
            int start = passage.line() + (int) passage.text().substring(0, passage.text().length() - text.length())
                    .chars().filter(c -> c == '\n').count();
            int cut = Math.min(140, text.length());
            if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
            String quote = text.substring(0, cut).stripTrailing();
            return Source.of(article, quote, start, start + (int) quote.chars().filter(c -> c == '\n').count());
        }

        Source citation(String text, String quote) {
            var verified = passage.cite(text, quote);
            if (verified == null) return null;
            return Source.of(article, verified.quote(), verified.line(), verified.endLine());
        }
    }

    static CommunityEvidence select(List<Article> articles, String question) {
        var previews = new ArrayList<Source>();
        var blocks = new ArrayList<Block>();
        for (Article article : articles) {
            List<Block> ranked = new ArrayList<>();
            // Limit per-request work on pathological Markdown with many tiny lines.
            String body = article.body();
            for (ReadingPassage passage : ReadingPassage.split(body.substring(0, Math.min(body.length(), 32_000)))) {
                String text = passage.text();
                int line = passage.line();
                for (int start = 0; start < text.length();) {
                    int end = Math.min(text.length(), start + WINDOW);
                    if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                    String part = text.substring(start, end);
                    if (!part.isBlank()) {
                        ranked.add(new Block(article, new ReadingPassage(line, part),
                                CommunityRanker.scorePassage(question, part)));
                    }
                    start = end;
                    line += (int) part.chars().filter(c -> c == '\n').count();
                }
            }
            if (ranked.isEmpty()) throw new CommunityLibrary.SourceChanged();
            ranked.sort(Comparator.comparingDouble(Block::score).reversed());
            previews.add(ranked.getFirst().preview());
            int remaining = BUDGET / articles.size();
            List<Block> kept = new ArrayList<>();
            for (Block block : ranked) {
                if (kept.size() >= MAX_BLOCKS_PER_POST) break;
                if (block.passage.text().length() > remaining) continue;
                kept.add(block);
                remaining -= block.passage.text().length();
            }
            kept.sort(Comparator.comparingInt(b -> b.passage.line()));
            blocks.addAll(kept);
        }
        return new CommunityEvidence(List.copyOf(previews), List.copyOf(blocks));
    }
}

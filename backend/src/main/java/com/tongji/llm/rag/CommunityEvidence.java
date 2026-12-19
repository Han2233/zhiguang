package com.tongji.llm.rag;

import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityLibrary.Article;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.ToDoubleFunction;

/** Every selected document gets a share of the prompt, including the last one. */
record CommunityEvidence(List<Source> previews, List<Block> blocks) {
    private static final int BUDGET = 8000;
    private static final int WINDOW = 800;
    private static final int MAX_BLOCKS_PER_POST = 24;

    record Block(Article article, ReadingPassage passage, double score, String section) {
        Block(Article article, ReadingPassage passage, double score) {
            this(article, passage, score, "");
        }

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

    private record PositionedBlock(int offset, Block block) {}
    private static final Comparator<PositionedBlock> BEST_FIRST =
            Comparator.comparingDouble((PositionedBlock entry) -> entry.block().score()).reversed()
                    .thenComparingInt(PositionedBlock::offset);

    static CommunityEvidence select(List<Article> articles, String question) {
        return forReply(articles, question, "");
    }

    static CommunityEvidence forReply(List<Article> articles, String question, String hints) {
        var previews = new ArrayList<Source>();
        var blocks = new ArrayList<Block>();
        var primary = CommunityRanker.passageScorer(question);
        var context = CommunityRanker.passageScorer(hints);
        // Keep the original question dominant. Context can break ties, never select other posts.
        ToDoubleFunction<String> scorer = hints.isBlank() ? primary : passage ->
                primary.applyAsDouble(passage) + Math.min(3, context.applyAsDouble(passage) * .4);
        for (Article article : articles) {
            int budget = BUDGET / articles.size();
            List<Block> kept = select(article, scorer, budget, CommunityRanker.isSummary(question));
            if (kept.isEmpty()) throw new CommunityLibrary.SourceChanged();
            previews.add(kept.getFirst().preview());
            kept.sort(Comparator.comparingInt(block -> block.passage().line()));
            blocks.addAll(kept);
        }
        return new CommunityEvidence(List.copyOf(previews), List.copyOf(blocks));
    }

    private static List<Block> select(Article article, ToDoubleFunction<String> scorer, int budget, boolean summary) {
        int window = Math.min(WINDOW, budget);
        var candidates = new PriorityQueue<>(MAX_BLOCKS_PER_POST, BEST_FIRST.reversed());
        String body = article.body();
        // A general summary receives evidence from across the chapter, including at low lexical scores.
        int bands = summary ? Math.max(1, budget / window / 2) : 0;
        var overview = new PositionedBlock[bands];
        article.forEachWindow(window, accept ->
                ReadingPassage.windows(body, window, (offset, passage) ->
                        accept.accept(new PublicEvidenceCache.Window(offset, passage, ""))), span -> {
            int offset = span.offset();
            var passage = span.passage();
            var positioned = new PositionedBlock(offset, new Block(article, passage,
                    scorer.applyAsDouble(passage.text())));
            candidates.add(positioned);
            if (candidates.size() > MAX_BLOCKS_PER_POST) candidates.remove();
            if (bands > 0) {
                int band = (int) ((long) offset * bands / body.length());
                if (overview[band] == null || BEST_FIRST.compare(positioned, overview[band]) < 0) {
                    overview[band] = positioned;
                }
            }
        });
        if (candidates.isEmpty()) return List.of();
        var selected = new ArrayList<PositionedBlock>();
        int remaining = budget;
        for (var entry : overview) {
            if (entry == null) continue;
            selected.add(entry);
            remaining -= entry.block().passage().text().length();
        }
        for (var entry : candidates.stream().sorted(BEST_FIRST).toList()) {
            if (selected.size() == MAX_BLOCKS_PER_POST) break;
            int length = entry.block().passage().text().length();
            if (length > remaining || selected.contains(entry)) continue;
            selected.add(entry);
            remaining -= length;
        }
        selected.sort(BEST_FIRST);
        return new ArrayList<>(selected.stream().map(PositionedBlock::block).toList());
    }
}

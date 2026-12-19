package com.tongji.llm.rag;

import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityEvidence.Block;
import com.tongji.llm.rag.CommunityLibrary.Article;

import java.util.*;
import java.util.regex.Pattern;
import java.util.function.Consumer;

/** Scan each source once, then distribute the remaining budget across the frozen result set. */
final class CommunityOverview {
    static final int BATCH = 4;
    static final int MAX_CHARS = 24_000;
    private static final int SPAN = 188;
    private static final int CANDIDATES = 12;
    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}[ \\t]+([^\\n]+)");
    private static final Comparator<Block> BEST = Comparator.comparingDouble(Block::score).reversed()
            .thenComparingInt(b -> b.passage().line());

    private CommunityOverview() {}

    record Digest(Source preview, List<Block> excerpts, int count) {}

    static Digest extract(Article original, String question, int count) {
        if (count < 2 || count > 100) throw new IllegalArgumentException("Invalid scope");
        String body = original.body();
        if (body.isBlank()) throw new CommunityLibrary.SourceChanged();
        // Do not retain the entire body after its batch is released.
        var article = new Article(original.row(), original.pageSha(), "");
        var query = new OverviewQuery(question);
        double title = query.titleWeight(article.row().title());
        var candidates = new PriorityQueue<>(CANDIDATES, BEST.reversed());
        // Width 0 identifies the heading-aware overview scan. Other widths are search windows.
        original.forEachWindow(0, accept -> scan(body, accept), window -> {
            double score = query.score(window.passage().text(), window.section(), window.offset() == 0) + title;
            var block = new Block(article, window.passage(), score, window.section());
            if (candidates.size() < CANDIDATES || BEST.compare(block, candidates.element()) < 0) {
                candidates.add(block);
                if (candidates.size() > CANDIDATES) candidates.remove();
            }
        });
        var kept = candidates.stream().sorted(BEST).toList();
        if (kept.isEmpty()) throw new CommunityLibrary.SourceChanged();
        return new Digest(kept.getFirst().preview(), kept, count);
    }

    private static void scan(String body, Consumer<PublicEvidenceCache.Window> accept) {
        var headings = HEADING.matcher(body);
        boolean nextHeading = headings.find();
        String section = "";
        int line = 1;
        for (int offset = 0; offset < body.length();) {
            if (nextHeading && offset == headings.start()) {
                String name = headings.group(1).strip();
                section = name.length() <= 72 ? name : "";
                nextHeading = headings.find();
            }
            int boundary = nextHeading ? headings.start() : body.length();
            int end = Math.min(offset + SPAN, boundary);
            boolean overlap = false;
            if (end < boundary) {
                int stop = end;
                while (stop > offset + SPAN / 2 && "。！？\n".indexOf(body.charAt(stop - 1)) < 0) stop--;
                if (stop > offset + SPAN / 2) end = stop;
                else {
                    if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
                    overlap = true;
                }
            }
            String text = body.substring(offset, end);
            if (!text.isBlank()) {
                accept.accept(new PublicEvidenceCache.Window(offset, new ReadingPassage(line, text), section));
            }
            int next = overlap ? end - 56 : end;
            if (next < end && Character.isLowSurrogate(body.charAt(next))) next--;
            for (int i = offset; i < next; i++) if (body.charAt(i) == '\n') line++;
            offset = next;
        }
    }

    private record Extra(Block block, double priority) {}

    static CommunityEvidence combine(List<Digest> digests) {
        Set<String> fingerprints = new HashSet<>();
        var materials = new ArrayList<Block>();
        var previews = new ArrayList<Source>();
        var extras = new ArrayList<Extra>();
        int budget = 0;
        int used = 0;
        for (Digest digest : digests) {
            previews.add(digest.preview());
            if (!fingerprints.add(digest.preview().contentSha256())) continue;
            // Every distinct body contributes. Pool the remaining space for high-value details
            // rather than cutting every article down to a pair of 120-character fragments.
            budget += Math.min(4_000, MAX_CHARS / digest.count());
            Block lead = digest.excerpts().getFirst();
            materials.add(lead);
            used += lead.passage().text().length();
            var sections = new HashSet<String>();
            sections.add(lead.section());
            var seen = new HashSet<String>();
            seen.add(lead.passage().text().strip());
            for (int i = 1; i < digest.excerpts().size(); i++) {
                Block candidate = digest.excerpts().get(i);
                if (!seen.add(candidate.passage().text().strip())) continue;
                double bonus = sections.add(candidate.section()) ? 0.75 : 0;
                extras.add(new Extra(candidate, candidate.score() + bonus - Math.log1p(i)));
            }
        }
        extras.sort(Comparator.comparingDouble(Extra::priority).reversed());
        // Bound the overhead of per-block metadata even for very short paragraphs.
        int maxBlocks = materials.size() + Math.min(40, materials.size() * 6);
        for (var extra : extras) {
            if (materials.size() >= maxBlocks) break;
            int size = extra.block().passage().text().length();
            if (used + size > budget) continue;
            materials.add(extra.block());
            used += size;
        }
        return new CommunityEvidence(List.copyOf(previews), List.copyOf(materials));
    }
}

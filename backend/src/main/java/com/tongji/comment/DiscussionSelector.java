package com.tongji.comment;

import com.tongji.llm.rag.DiscussionWriter.Entry;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;

/** Bounded, local selection. Popularity, novelty and authorship compete in separate pools. */
final class DiscussionSelector {
    static final int MAX_ENTRIES = 40;
    static final int MAX_CHARS = 8_000;
    private static final int BUCKETS = 1 << 17;
    private static final Pattern SPACING = Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private static final Pattern QUESTION = Pattern.compile("[?？]|请问|怎么|能否|有没有|是不是|为什么|吗$");
    private static final Pattern QUALIFIER = Pattern.compile(
            "需要|必须|得先|只能|仅限|改为|改成|更正|别忘|记得|注意|前提|除非|如果|否则|不再|不能|不行|无法|不支持|换成|要求|提前|不一定|不同意|相反|例外|[0-9]+[:：年月日点时]");
    private final Map<String, Entry> context = new HashMap<>();
    private final Set<String> selectedBodies = new HashSet<>();
    private final Map<String, Entry> selected = new LinkedHashMap<>();
    private final List<Candidate> pool = new ArrayList<>();
    private final int[] support = new int[BUCKETS];
    private final BitSet covered = new BitSet(BUCKETS);
    private int remaining = MAX_CHARS;

    static List<Entry> select(List<Entry> rows) {
        if (rows.size() <= MAX_ENTRIES && rows.stream().mapToInt(e -> e.body().length()).sum() <= MAX_CHARS) {
            return List.copyOf(rows);
        }
        return new DiscussionSelector().rank(rows);
    }

    private List<Entry> rank(List<Entry> rows) {
        var repetitions = new HashMap<String, Integer>();
        int[] last = new int[BUCKETS];
        int index = 0;
        for (var row : rows) {
            context.put(row.id(), row);
            String text = Normalizer.normalize(row.body(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            String norm = SPACING.matcher(text).replaceAll("");
            if (norm.isEmpty()) continue;
            int copies = repetitions.merge(row.isAuthor() + ":" + norm, 1, Integer::sum);
            // Count each phrase once per comment. Cap exact reposts so a single paste storm
            // cannot monopolize the ranking. Hash collisions never affect IDs or quotes.
            if (copies > 8) continue;
            int[] grams = grams(norm);
            index++;
            for (int gram : grams) {
                if (last[gram] != index) support[gram]++;
                last[gram] = index;
            }
            if (copies == 1) pool.add(new Candidate(row, grams));
        }
        if (pool.isEmpty()) return List.of(rows.getLast());
        for (var candidate : pool) candidate.score(support);
        // Reserve space across lanes even when every message is close to the 500-character limit.
        take("作者补充", c -> c.row.isAuthor(), c -> c.detail, 2);
        take("讨论主题", c -> !c.row.isAuthor() && !c.question && c.theme > 0, c -> c.theme, 2);
        take("独特信息", c -> !c.row.isAuthor() && !c.question && c.detail >= 2.6, c -> c.detail, 2);
        take("不同细节", c -> !c.row.isAuthor() && !c.question, c -> c.detail, 1);
        take("作者补充", c -> c.row.isAuthor(), c -> c.detail, 2);
        take("讨论主题", c -> !c.row.isAuthor() && !c.question && c.theme > 0, c -> c.theme, 4);
        take("独特信息", c -> !c.row.isAuthor() && !c.question && c.detail >= 2.6, c -> c.detail, 3);
        take("不同细节", c -> !c.row.isAuthor() && !c.question, c -> c.detail, 3);
        take("疑问", c -> !c.row.isAuthor() && c.question, c -> c.theme + c.detail, 3);

        // Pair a reply with its immediate parent before filling spare slots. The parent
        // must come from the very same visible-human snapshot, including after deletion.
        for (Entry item : List.copyOf(selected.values())) {
            if (item.parentId() == null) continue;
            Entry parent = context.get(item.parentId());
            if (parent != null) add(parent, "上文");
        }
        List<Entry> ordered = rows.stream().sorted(Comparator.comparingLong(r -> Long.parseLong(r.id()))).toList();
        add(ordered.getFirst(), "较早留言");
        add(ordered.getLast(), "近期留言");
        take("其他讨论", c -> true, c -> c.theme + c.detail, MAX_ENTRIES);
        return selected.values().stream().sorted(Comparator.comparingLong(r -> Long.parseLong(r.id()))).toList();
    }

    private void take(String label, Predicate<Candidate> eligible, ToDoubleFunction<Candidate> score, int limit) {
        var ranked = pool.stream().filter(eligible).sorted(Comparator.comparingDouble(score).reversed()
                .thenComparing(Comparator.comparingLong((Candidate c) -> Long.parseLong(c.row.id())).reversed())).toList();
        for (var c : ranked) {
            if (limit == 0 || selected.size() >= MAX_ENTRIES) break;
            if (selected.containsKey(c.row.id())) continue;
            int overlap = 0;
            for (int gram : c.grams) if (covered.get(gram)) overlap++;
            if (!c.row.isAuthor() && overlap >= c.grams.length * .55) continue;
            if (add(c.row, label)) {
                for (int gram : c.grams) covered.set(gram);
                limit--;
            }
        }
    }

    private boolean add(Entry row, String label) {
        if (selected.size() >= MAX_ENTRIES || selected.containsKey(row.id()) || row.body().length() > remaining) return false;
        if (!selectedBodies.add(row.isAuthor() + ":" + row.body()) && !"上文".equals(label)) return false;
        remaining -= row.body().length();
        selected.put(row.id(), new Entry(row.id(), row.rootId(), row.parentId(), row.isAuthor(), row.body(), label));
        return true;
    }

    private static int[] grams(String text) {
        int[] points = text.codePoints().toArray();
        int width = Math.min(4, points.length);
        int[] result = new int[points.length - width + 1];
        for (int i = 0; i < result.length; i++) {
            int h = 0;
            for (int j = 0; j < width; j++) h = 16777619 * h ^ points[i + j];
            result[i] = (h ^ (h >>> 16)) & (BUCKETS - 1);
        }
        return result;
    }

    private static final class Candidate {
        final Entry row;
        final int[] grams;
        final boolean question;
        double theme;
        double detail;

        Candidate(Entry row, int[] grams) {
            this.row = row;
            this.grams = grams;
            question = QUESTION.matcher(row.body()).find();
        }

        void score(int[] freq) {
            int rare = 0;
            double common = 0;
            for (int gram : grams) {
                if (freq[gram] <= 2) rare++;
                common += Math.log(freq[gram]);
            }
            double substance = Math.min(1, grams.length / 10.0);
            theme = substance * common / grams.length;
            detail = substance * (2.0 * rare / grams.length + Math.log1p(Math.min(24, rare)) * .4)
                    + (QUALIFIER.matcher(row.body()).find() ? .8 : 0)
                    + (row.parentId() == null ? 0 : .2);
        }
    }
}

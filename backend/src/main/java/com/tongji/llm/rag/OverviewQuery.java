package com.tongji.llm.rag;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;

/** Search-only normalization. Never apply this transform to text displayed as a quote. */
final class OverviewQuery {
    private static final char[] HAN = loadHan();
    private static final Pattern CONDITION = Pattern.compile(
            "但[是凡]?|然而|除非|仅限|例外|相反|不适合|不建议|只有|前提|如果|须|禁止|注意|不能|无法|缺点|条件|限制|否则");
    private static final Pattern LATE_QUERY = Pattern.compile("夜|晚上|凌晨|末班|[2２][0-4０-４][：:]");
    private static final Pattern LATE_DETAIL = Pattern.compile("夜间|夜班|夜宵|晚上|深夜|凌晨|午夜|末班|停运|通宵|翌日|23[:时]|00:|24小时");
    private static final Pattern SOURCE = Pattern.compile("^(?:本文转载|原文链接|内容来源|图片来源|版权声明|资料来源|作者简介|https?://)");
    private final String topic;
    private final boolean late;
    private final ToDoubleFunction<String> scorer;

    OverviewQuery(String question) {
        topic = fold(CommunityRanker.topic(question));
        late = LATE_QUERY.matcher(topic).find();
        scorer = CommunityRanker.passageScorer(topic);
    }

    double titleWeight(String name) {
        if (name == null || name.isBlank()) return 0;
        String title = fold(name);
        // A named source can be far down the search results. Don't require exact title suffixes.
        double affinity = scorer.applyAsDouble(title);
        if (topic.contains(title)) affinity += 3;
        return Math.min(8, affinity);
    }

    double score(String content, String section, boolean lead) {
        String text = fold(content);
        if (SOURCE.matcher(text).find()) return -3;
        double score = scorer.applyAsDouble(text) + 0.45 * scorer.applyAsDouble(fold(section));
        if (CONDITION.matcher(text).find()) score += 0.65;
        if (late && LATE_DETAIL.matcher(text).find()) score += 3;
        if (lead) score += 0.55;
        if (text.length() < 14) score -= 0.8;
        return score;
    }

    private static String fold(String text) {
        char[] chars = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).toCharArray();
        for (int i = 0; i < chars.length; i++) {
            int index = chars[i] - 0x4e00;
            if (index >= 0 && index < HAN.length && HAN[index] != 0) chars[i] = HAN[index];
        }
        return new String(chars);
    }

    // One-to-one pairs for U+4E00..U+9FFF, generated in isolation with ICU Traditional-Simplified.
    private static char[] loadHan() {
        char[] mapping = new char[0xa000 - 0x4e00];
        try (var input = OverviewQuery.class.getResourceAsStream("/overview-han.txt")) {
            if (input == null) throw new IllegalStateException("Missing overview-han.txt");
            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            String pair;
            while ((pair = reader.readLine()) != null) mapping[pair.charAt(0) - 0x4e00] = pair.charAt(1);
            return mapping;
        } catch (IOException error) {
            throw new IllegalStateException("Invalid overview character table", error);
        }
    }
}

package com.tongji.llm.rag;

import com.tongji.knowpost.model.CommunitySource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

public final class MixedRecall {
    private static String decode(String value) {
        return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private static BaseCommunityRanker.Entry baselineCandidate(CommunityRanker.Entry document, String query) {
        String body = document.body();
        if (body.length() > 16_000) {
            var row = new CommunitySource(document.id(), 1L, document.title(), "", "", "", null, null, null, 0);
            var article = new CommunityLibrary.Article(row, "", ReadingPassage.normalize(body));
            body = BaseCommunityEvidence.select(List.of(article), query).blocks().stream()
                    .map(block -> block.passage().text()).collect(Collectors.joining("\n"));
        }
        return new BaseCommunityRanker.Entry(document.id(), document.title(), document.metadata(), body);
    }

    private static CommunityRanker.Entry candidate(CommunityRanker.Entry document, String query) {
        if (document.body().length() <= 16_000) return document;
        var row = new CommunitySource(document.id(), 1L, document.title(), "", "", "", null, null, null, 0);
        var article = new CommunityLibrary.Article(row, "", ReadingPassage.normalize(document.body()));
        String excerpts = CommunityEvidence.select(List.of(article), query).blocks().stream()
                .map(block -> block.passage().text()).collect(Collectors.joining("\n"));
        return new CommunityRanker.Entry(document.id(), document.title(), document.metadata(), excerpts);
    }

    private static String identifiers(List<Long> ids) {
        return ids.stream().map(Object::toString).collect(Collectors.joining(","));
    }

    public static void main(String[] args) throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            int count = Integer.parseInt(input.readLine());
            var documents = new ArrayList<CommunityRanker.Entry>(count);
            var oldDocuments = new ArrayList<OldCommunityRanker.Entry>(300);
            for (int i = 0; i < count; i++) {
                var parts = input.readLine().split("\t", -1);
                String title = decode(parts[0]);
                String metadata = decode(parts[1]);
                String body = decode(parts[2]);
                documents.add(new CommunityRanker.Entry(i, title, metadata, body));
                if (i < 300) oldDocuments.add(new OldCommunityRanker.Entry(i, title, metadata, body));
            }
            String line;
            while ((line = input.readLine()) != null) {
                var parts = line.split("\t", -1);
                String question = decode(parts[0]);
                var fixed = documents.subList(0, 300).stream().map(d -> baselineCandidate(d, question)).toList();
                var ordered = new ArrayList<Long>();
                for (String id : parts[1].split(",")) {
                    if (!id.isEmpty()) ordered.add(Long.parseLong(id));
                }
                var recalled = ordered.stream().map(id -> documents.get(id.intValue())).toList();
                var baseline = recalled.stream().map(d -> baselineCandidate(d, question)).toList();
                var working = recalled.stream().map(d -> candidate(d, question)).toList();
                System.out.println(identifiers(OldCommunityRanker.candidates(question, oldDocuments)) + "\t"
                        + identifiers(BaseCommunityRanker.candidates(question, fixed)) + "\t"
                        + identifiers(BaseCommunityRanker.candidates(question, baseline)) + "\t"
                        + identifiers(CommunityRanker.candidates(question, working, ordered)));
            }
        }
    }
}

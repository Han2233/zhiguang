package com.tongji.llm.rag;

import com.tongji.knowpost.model.CommunitySource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/** Run the actual cross-post evidence selector with exactly one chosen source. */
public class EvidenceProbe {
    private static String read(String field) {
        return new String(Base64.getDecoder().decode(field), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = lines.readLine()) != null;) {
            var fields = line.split("\t");
            String title = read(fields[0]), query = read(fields[1]), body = read(fields[2]);
            var row = new CommunitySource(1L, 2L, title, "reader", "", null, "local", "a".repeat(64), null, 1);
            var doc = new CommunityLibrary.Article(row, row.contentSha256(), body);
            var selected = CommunityEvidence.select(List.of(doc), query);
            StringBuilder out = new StringBuilder();
            for (var block : selected.blocks()) {
                if (out.length() != 0) out.append('\t');
                out.append(block.passage().line()).append(':').append(Base64.getEncoder().encodeToString(
                        block.passage().text().getBytes(StandardCharsets.UTF_8)));
            }
            System.out.println(out);
        }
    }
}

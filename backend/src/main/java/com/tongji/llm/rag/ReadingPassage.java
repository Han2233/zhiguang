package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.List;

/** Offsets refer to the Markdown source, never to the rendered HTML or the vector index. */
record ReadingPassage(int line, String text) {
    static String normalize(String s) {
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    static List<ReadingPassage> split(String source) {
        String[] lines = normalize(source).split("\n", -1);
        var passages = new ArrayList<ReadingPassage>();
        int start = 0;
        StringBuilder block = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank() || block.length() + line.length() > 1000 || line.startsWith("#")) {
                if (!block.isEmpty()) {
                    passages.add(new ReadingPassage(start, block.toString()));
                    block.setLength(0);
                }
            }
            if (line.isBlank()) continue;
            if (block.isEmpty()) start = i + 1;
            else block.append('\n');
            block.append(line);
        }
        if (!block.isEmpty()) passages.add(new ReadingPassage(start, block.toString()));
        return passages;
    }

    /** Only unambiguous spans in the current body can be used as long-article evidence. */
    static ReadingPassage locate(String source, String text) {
        String needle = normalize(text).strip();
        if (needle.isEmpty()) return null;
        int offset = source.indexOf(needle);
        if (offset < 0 || offset != source.lastIndexOf(needle)) return null;
        return new ReadingPassage(1 + newlines(source, offset), needle);
    }

    private static int newlines(String value, int until) {
        int count = 0;
        for (int i = 0; i < until; i++) if (value.charAt(i) == '\n') count++;
        return count;
    }

    ReadingEvent cite(String answer, String excerpt) {
        String quote = normalize(excerpt).strip();
        if (quote.length() < 4 || quote.length() > 200 || answer.isBlank() || answer.length() > 400) return null;
        int offset = text.indexOf(quote);
        if (offset < 0 || offset != text.lastIndexOf(quote)) return null;
        int from = line + newlines(text, offset);
        return new ReadingEvent("claim", answer.strip(), quote, from, from + newlines(quote, quote.length()));
    }
}

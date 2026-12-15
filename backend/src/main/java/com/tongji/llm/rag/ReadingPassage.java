package com.tongji.llm.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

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

    /** Scan normalized Markdown once. Preserve the actual line breaks between a heading and its lead. */
    static void windows(String body, int window, BiConsumer<Integer, ReadingPassage> accept) {
        if (window <= 160) throw new IllegalArgumentException("window too small for overlap");
        int line = 1;
        for (int offset = 0; offset < body.length();) {
            if (body.charAt(offset) == '\n') {
                line++;
                offset++;
                continue;
            }
            int end = Math.min(body.length(), offset + window);
            int scan = afterHeading(body, offset, end);
            int boundary = -1;
            for (int i = scan; i + 1 < end; i++) {
                if (body.charAt(i) == '\n' && (body.charAt(i + 1) == '\n' || body.charAt(i + 1) == '#')) {
                    boundary = i + 1;
                    break;
                }
            }
            boolean hardCut = false;
            if (boundary >= 0) end = boundary;
            else if (end < body.length()) {
                int min = Math.max(scan, offset + window / 2);
                int stop = end;
                while (stop > min && body.charAt(stop - 1) != '\n') stop--;
                if (stop > min) end = stop;
                else {
                    hardCut = true;
                    if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
                }
            }
            String text = body.substring(offset, end);
            if (!text.isBlank()) accept.accept(offset, new ReadingPassage(line, text));
            int next = end;
            if (hardCut) {
                next -= 80;
                if (Character.isLowSurrogate(body.charAt(next))) next--;
            }
            for (int i = offset; i < next; i++) if (body.charAt(i) == '\n') line++;
            offset = next;
        }
    }

    private static int afterHeading(String text, int start, int end) {
        if (start > 0 && text.charAt(start - 1) != '\n') return start;
        int i = start;
        while (i < end && text.charAt(i) == '#') i++;
        if (i == start || i - start > 6 || i == end || (text.charAt(i) != ' ' && text.charAt(i) != '\t')) return start;
        while (i < end && text.charAt(i) != '\n') i++;
        while (i < end && Character.isWhitespace(text.charAt(i))) i++;
        return i < end && text.charAt(i) != '#' ? i : start;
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

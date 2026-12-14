package com.tongji.llm.rag;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReadingEvent(String type, String text, String quote, Integer line, Integer endLine) {
    static ReadingEvent message(String type, String text) {
        return new ReadingEvent(type, text, null, null, null);
    }
}

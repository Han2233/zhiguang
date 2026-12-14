package com.tongji.comment;

import com.tongji.comment.CommentStore.Cursor;
import com.tongji.comment.CommentStore.Problem;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

final class CommentCursor {
    private CommentCursor() {}

    static String encode(long postId, Long rootId, Cursor cursor) {
        String text = postId + ":" + scope(rootId) + ":" + cursor.createdAt() + ":" + cursor.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.US_ASCII));
    }

    static Cursor decode(String encoded, long postId, Long rootId) {
        if (encoded == null) return null;
        if (encoded.length() > 112 || !encoded.matches("[A-Za-z0-9_-]+")) throw invalid();
        try {
            String text = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.US_ASCII);
            String[] fields = text.split(":", -1);
            if (fields.length != 4 || !fields[0].equals(Long.toString(postId)) ||
                    !fields[1].equals(Long.toString(scope(rootId)))) throw invalid();
            long createdAt = Long.parseLong(fields[2]);
            long id = Long.parseLong(fields[3]);
            if (createdAt <= 0 || id <= 0) throw invalid();
            return new Cursor(createdAt, id);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static long scope(Long rootId) {
        return rootId == null ? 0L : rootId;
    }

    private static Problem invalid() {
        return new Problem(HttpStatus.BAD_REQUEST, "评论分页位置无效，请重新加载。");
    }
}

package com.tongji.comment;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.token.JwtService;
import com.tongji.comment.CommentStore.Comment;
import com.tongji.comment.CommentStore.Location;
import com.tongji.comment.CommentStore.Page;
import com.tongji.comment.CommentStore.Problem;
import com.tongji.comment.CommentStore.Write;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/knowposts/{postId}/comments")
@RequiredArgsConstructor
public class CommentController {
    private static final int MAX_BYTES = 8 * 1024;
    private static final int MAX_COMMENT = 500;
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Set<String> WRITE_FIELDS = Set.of("body", "parentId", "requestId", "askAssistant");
    private final CommentStore store;
    private final DiscussionSummary discussion;
    private final JwtService jwtService;
    private final ObjectMapper json;

    @GetMapping
    ResponseEntity<Page> list(@PathVariable("postId") String postId,
                              @RequestParam(name = "rootId", required = false) String rootId,
                              @RequestParam(name = "cursor", required = false) String cursor,
                              @RequestParam(name = "limit", defaultValue = "10") String limit,
                              @AuthenticationPrincipal Jwt jwt) {
        long post = id(postId);
        Long root = rootId == null ? null : id(rootId);
        return response(store.list(post, root, CommentCursor.decode(cursor, post, root), pageSize(limit), viewer(jwt)));
    }

    @GetMapping("/{id}")
    ResponseEntity<Location> locate(@PathVariable("postId") String postId, @PathVariable("id") String id,
                                    @AuthenticationPrincipal Jwt jwt) {
        return response(store.locate(id(postId), id(id), viewer(jwt)));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Comment> create(@PathVariable("postId") String postId, HttpServletRequest request,
                                   @AuthenticationPrincipal Jwt jwt) {
        return response(store.create(id(postId), author(jwt), read(request)));
    }

    @PostMapping("/summary")
    ResponseEntity<DiscussionSummary.Result> summary(@PathVariable("postId") String postId) {
        return response(discussion.summarize(id(postId)));
    }

    @PostMapping("/{id}/retry")
    ResponseEntity<Comment> retry(@PathVariable("postId") String postId, @PathVariable("id") String id,
                                  @AuthenticationPrincipal Jwt jwt) {
        return response(store.retry(id(postId), id(id), author(jwt)));
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@PathVariable("postId") String postId, @PathVariable("id") String id,
                                @AuthenticationPrincipal Jwt jwt) {
        store.delete(id(postId), id(id), author(jwt));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<Map<String, String>> problem(Problem problem) {
        return ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore())
                .body(Map.of("message", problem.getMessage()));
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private Long viewer(Jwt jwt) {
        return jwt == null ? null : author(jwt);
    }

    private long author(Jwt jwt) {
        if (jwt != null && "access".equals(jwtService.extractTokenType(jwt))) {
            try {
                long id = jwtService.extractUserId(jwt);
                if (id > 0) return id;
            } catch (IllegalArgumentException invalid) {
                // Signed credentials must also contain a valid user ID.
            }
        }
        throw new Problem(HttpStatus.UNAUTHORIZED, "请登录后发送或删除评论。");
    }

    private Write read(HttpServletRequest request) {
        JsonNode data;
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new Problem(HttpStatus.PAYLOAD_TOO_LARGE, "评论内容过长。");
            data = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
        } catch (IOException malformed) {
            throw badRequest("评论格式有误，请重新发送。");
        }
        if (data == null || !data.isObject()) throw badRequest("评论格式有误，请重新发送。");
        var keys = data.fieldNames();
        while (keys.hasNext()) {
            if (!WRITE_FIELDS.contains(keys.next())) throw badRequest("评论格式有误，请重新发送。");
        }

        JsonNode value = data.path("body");
        String body = value.isTextual() ? value.textValue().strip() : "";
        if (body.isBlank() || body.codePointCount(0, body.length()) > MAX_COMMENT ||
                body.codePoints().anyMatch(cp -> cp == 0 || (cp >= 0xd800 && cp <= 0xdfff))) {
            throw badRequest("请输入 1 到 500 字的评论。");
        }
        JsonNode parent = data.path("parentId");
        Long parentId = parent.isMissingNode() || parent.isNull() ? null : id(parent.textValue());
        String requestId = data.path("requestId").textValue();
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw badRequest("评论请求编号无效，请重新发送。");
        }
        JsonNode ask = data.path("askAssistant");
        if (!ask.isMissingNode() && !ask.isBoolean()) throw badRequest("评论格式有误，请重新发送。");
        return new Write(body, parentId, requestId.replace("-", ""), ask.asBoolean(false));
    }

    private static long id(String value) {
        if (value != null && value.matches("[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException overflow) {
                // An unsigned database ID outside the server's supported range is invalid.
            }
        }
        throw badRequest("文章或评论编号无效。");
    }

    private static int pageSize(String value) {
        if (value.matches("[1-9][0-9]?")) {
            int limit = Integer.parseInt(value);
            if (limit <= 30) return limit;
        }
        throw badRequest("每页可读取 1 到 30 条评论。");
    }

    private static Problem badRequest(String message) {
        return new Problem(HttpStatus.BAD_REQUEST, message);
    }
}

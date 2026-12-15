package com.tongji.llm.rag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.token.JwtService;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.common.exception.BusinessException;
import com.tongji.llm.rag.SavedChatStore.Entry;
import com.tongji.llm.rag.SavedChatStore.Problem;
import com.tongji.llm.rag.SavedChatStore.Write;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.function.LongSupplier;

@RestController
@RequestMapping("/api/v1/assistant/chats")
@RequiredArgsConstructor
public class SavedChatController {
    private static final int MAX_BYTES = 256 * 1024;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final JwtService jwtService;
    private final SavedChatStore store;
    private final ObjectMapper json;
    private final PrivateCommentSource comments;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Snapshot(long updatedAt, String postId, JsonNode data) {}

    @GetMapping
    public ResponseEntity<Map<String, List<Entry>>> list(@AuthenticationPrincipal Jwt jwt) {
        return privateResponse(Map.of("items", store.list(owner(jwt))));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Snapshot> get(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id) throws IOException {
        var stored = store.find(owner(jwt), chatId(id));
        JsonNode data = json.readTree(stored.json());
        if (stored.postId() != null) checkFocus(Long.parseLong(stored.postId()), data.path("turns"));
        return privateResponse(new Snapshot(stored.updatedAt(), stored.postId(), data));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Entry> put(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id,
                                      HttpServletRequest request) {
        long owner = owner(jwt);
        String chatId = chatId(id);
        Write write = validate(read(request));
        if (write.postId() != null) checkFocus(write.postId(), write.data().path("turns"));
        return privateResponse(store.put(owner, chatId, write));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id,
                                       @RequestParam(name = "expectedUpdatedAt", required = false) String version) {
        long owner = owner(jwt);
        store.delete(owner, chatId(id), revision(() -> Long.parseLong(version)));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<Map<String, String>> problem(Problem problem) {
        return ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore())
                .body(Map.of("message", problem.getMessage()));
    }

    private static <T> ResponseEntity<T> privateResponse(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    private long owner(Jwt jwt) {
        if (jwt == null || !"access".equals(jwtService.extractTokenType(jwt))) {
            throw new Problem(HttpStatus.UNAUTHORIZED, "请登录后查看或保存对话。");
        }
        try {
            long id = jwtService.extractUserId(jwt);
            if (id > 0) return id;
        } catch (IllegalArgumentException invalid) {
            // A valid signature does not imply that the required account claim is present.
        }
        throw new Problem(HttpStatus.UNAUTHORIZED, "登录已失效，请重新登录。");
    }

    private JsonNode read(HttpServletRequest request) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new Problem(HttpStatus.PAYLOAD_TOO_LARGE, "对话太长，无法保存。");
            return json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
        } catch (IOException malformed) {
            throw invalid();
        }
    }

    private static Write validate(JsonNode root) {
        fields(root, "postId", "data", "expectedUpdatedAt");
        Long expected = null;
        if (root.has("expectedUpdatedAt")) {
            JsonNode value = root.get("expectedUpdatedAt");
            if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
            expected = revision(value::longValue);
        }
        JsonNode data = root.path("data");
        String kind = text(data.path("kind"), 7);
        Long postId = root.has("postId") ? postId(root.path("postId")) : null;
        boolean article = "article".equals(kind);
        String articleTitle = null;
        Set<Long> selection = new HashSet<>();
        if (article && postId != null) {
            fields(data, "kind", "articleTitle", "hash", "turns");
            if (!SHA256.matcher(text(data.path("hash"), 64)).matches()) throw invalid();
            if (data.has("articleTitle")) articleTitle = boundedText(data.get("articleTitle"), 256);
        } else if ("search".equals(kind) && postId == null) {
            fields(data, "kind", "turns", "selected");
            for (JsonNode item : array(data.path("selected"), 0, 5)) {
                fields(item, "id", "title");
                boundedText(item.path("title"), 256);
                if (!selection.add(postId(item.path("id")))) throw invalid();
            }
        } else {
            throw invalid();
        }

        JsonNode turns = array(data.path("turns"), 1, 200);
        String title = text(turns.get(0).path("question"), 400);
        Map<Long, Document> documents = Map.of();
        boolean general = false;
        for (JsonNode turn : turns) {
            if (article) fields(turn, "question", "claims", "insufficient", "explanation", "focus");
            else fields(turn, "question", "claims", "insufficient", "explanation", "sources");
            text(turn.path("question"), 400);
            JsonNode claims = array(turn.path("claims"), 0, 3);
            boolean explanation = turn.has("explanation");
            if (explanation) {
                if (!claims.isEmpty() || turn.has("insufficient")) throw invalid();
                text(turn.get("explanation"), 400);
            } else if (turn.has("insufficient")) text(turn.get("insufficient"), 400);
            else if (claims.isEmpty()) throw invalid();

            // A repeated large batch may omit previews. Only inherit from a validated, fixed scope.
            boolean inherited = !article && !turn.has("sources") && documents.size() > 5
                    && turns.get(0).path("sources").size() > 5;
            Map<Long, Document> sources = article ? Map.of() : inherited ? documents : sources(turn.path("sources"));
            if (!article && explanation && sources.isEmpty()) general = true;
            if (general && (!selection.isEmpty() || !sources.isEmpty())) throw invalid();
            if (!documents.isEmpty() && !documents.equals(sources)) throw invalid();
            documents = sources;
            for (JsonNode claim : claims) {
                text(claim.path("text"), 400);
                if (article) {
                    fields(claim, "type", "text", "quote", "line", "endLine");
                    if (!"claim".equals(claim.path("type").textValue())) throw invalid();
                    quote(claim);
                } else {
                    fields(claim, "text", "citations");
                    for (JsonNode citation : array(claim.path("citations"), 1, 3)) {
                        Document doc = document(citation);
                        if (!doc.equals(sources.get(doc.id()))) throw invalid();
                    }
                }
            }
        }
        // A no-result search can still have manually selected articles.
        if (!documents.isEmpty() && !documents.keySet().containsAll(selection)) throw invalid();
        return new Write(postId, title, articleTitle, turns.size(), expected, data);
    }

    private void checkFocus(long postId, JsonNode turns) {
        Set<Long> ids = new HashSet<>();
        for (JsonNode turn : turns) {
            if (!turn.has("focus")) continue;
            try {
                ReadingFocus focus = ReadingFocus.parse(turn.get("focus"));
                if (focus == null) throw invalid();
                if (focus instanceof ReadingFocus.Comment comment) ids.add(comment.id());
            } catch (BusinessException malformed) {
                throw invalid();
            }
        }
        if (!ids.isEmpty() && !comments.allVisible(postId, ids)) {
            throw new Problem(HttpStatus.GONE, "引用的评论已不可用，暂时无法访问这条对话。");
        }
    }

    private record Document(long id, String version, String hash, String title, String author) {}

    private static Map<Long, Document> sources(JsonNode value) {
        Map<Long, Document> sources = new HashMap<>();
        for (JsonNode item : array(value, 0, 100)) {
            Document doc = document(item);
            if (sources.put(doc.id(), doc) != null) throw invalid();
        }
        return sources;
    }

    private static Document document(JsonNode item) {
        fields(item, "postId", "title", "author", "version", "contentSha256", "quote", "line", "endLine");
        String version = text(item.path("version"), 64);
        String hash = text(item.path("contentSha256"), 64);
        if (!SHA256.matcher(version).matches() || !SHA256.matcher(hash).matches()) throw invalid();
        quote(item);
        return new Document(postId(item.path("postId")), version, hash, text(item.path("title"), 256),
                boundedText(item.path("author"), 64));
    }

    private static void quote(JsonNode item) {
        text(item.path("quote"), 1200);
        JsonNode line = item.path("line");
        JsonNode end = item.path("endLine");
        if (!line.isIntegralNumber() || !line.canConvertToInt() || !end.isIntegralNumber() || !end.canConvertToInt() ||
                line.intValue() < 1 || end.intValue() < line.intValue() || end.intValue() - line.intValue() > 1200) {
            throw invalid();
        }
    }

    private static void fields(JsonNode value, String... allowed) {
        if (value == null || !value.isObject()) throw invalid();
        Set<String> keys = Set.of(allowed);
        var fields = value.fieldNames();
        while (fields.hasNext()) if (!keys.contains(fields.next())) throw invalid();
    }

    private static JsonNode array(JsonNode value, int min, int max) {
        if (!value.isArray() || value.size() < min || value.size() > max) throw invalid();
        return value;
    }

    private static String boundedText(JsonNode value, int max) {
        if (!value.isTextual() || value.textValue().length() > max) throw invalid();
        String text = value.textValue();
        if (text.codePoints().anyMatch(point -> point >= 0xD800 && point <= 0xDFFF)) throw invalid();
        return text;
    }

    private static String text(JsonNode value, int max) {
        String text = boundedText(value, max);
        if (text.isBlank()) throw invalid();
        return text;
    }

    private static long postId(JsonNode value) {
        String text = text(value, 19);
        if (!text.matches("[1-9][0-9]*")) throw invalid();
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException malformed) {
            throw invalid();
        }
    }

    private static long revision(LongSupplier supplier) {
        try {
            long revision = supplier.getAsLong();
            if (revision < 1 || revision >= MAX_SAFE_INTEGER) throw invalid();
            return revision;
        } catch (NumberFormatException malformed) {
            throw invalid();
        }
    }

    private static String chatId(String id) {
        if (!ID.matcher(id).matches()) throw invalid();
        return id;
    }

    private static Problem invalid() {
        return new Problem(HttpStatus.BAD_REQUEST, "对话记录的格式有误。");
    }
}

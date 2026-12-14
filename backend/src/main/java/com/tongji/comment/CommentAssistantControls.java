package com.tongji.comment;

import com.tongji.auth.token.JwtService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/knowposts/{postId}/comments")
@RequiredArgsConstructor
public class CommentAssistantControls {
    private final JwtService jwtService;
    private final JdbcTemplate jdbc;
    private final CommentStore comments;

    @PostMapping("/assistant")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void setEnabled(@PathVariable("postId") long postId, @RequestParam("enabled") boolean enabled,
                           @AuthenticationPrincipal Jwt jwt) {
        long owner = actor(jwt);
        var allowed = jdbc.queryForList("""
                SELECT id FROM know_posts WHERE id=? AND creator_id=? AND status='published' AND visible='public'
                FOR UPDATE
                """, Long.class, postId, owner);
        if (allowed.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (enabled) {
            jdbc.update("DELETE FROM knowpost_assistant_disabled WHERE post_id=?", postId);
            return;
        }
        if (jdbc.queryForList("SELECT post_id FROM knowpost_assistant_disabled WHERE post_id=?",
                Long.class, postId).isEmpty()) {
            jdbc.update("INSERT INTO knowpost_assistant_disabled (post_id) VALUES (?)", postId);
        }
        jdbc.update("""
                UPDATE knowpost_comment_task SET state='cancelled',lease_until_ms=NULL,generation=generation+1
                WHERE post_id=? AND state IN ('pending','running')
                """, postId);
    }

    @PostMapping("/{id}/report")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void report(@PathVariable("postId") long postId, @PathVariable("id") long id,
                       @AuthenticationPrincipal Jwt jwt) {
        long user = actor(jwt);
        try {
            if (!comments.locate(postId, id, user).target().assistant()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        } catch (CommentStore.Problem missing) {
            throw new ResponseStatusException(missing.status);
        }
        try {
            jdbc.update("INSERT INTO knowpost_assistant_report (comment_id, reporter_id, created_at_ms) VALUES (?,?,?)",
                    id, user, System.currentTimeMillis());
        } catch (DuplicateKeyException repeated) {
            // Retrying a report should not create a second review item.
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Void> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore()).build();
    }

    private long actor(Jwt jwt) {
        if (jwt == null || !"access".equals(jwtService.extractTokenType(jwt))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return jwtService.extractUserId(jwt);
    }
}

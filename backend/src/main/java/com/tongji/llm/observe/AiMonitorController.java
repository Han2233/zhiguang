package com.tongji.llm.observe;

import com.tongji.auth.token.JwtService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

@RestController
@RequestMapping("/api/v1/ai-monitor")
@PropertySource(value = "file:./ai-monitor.properties", ignoreResourceNotFound = true)
class AiMonitorController {
    private final JwtService tokens;
    private final AiMonitor monitor;
    private final Set<Long> admins;
    private final boolean enabled;

    AiMonitorController(JwtService tokens, AiMonitor monitor,
                        @Value("${zhiguang.ai.monitor.admin-ids:}") Set<Long> admins,
                        @Value("${zhiguang.ai.observation.enabled:true}") boolean enabled) {
        this.tokens = tokens;
        this.monitor = monitor;
        this.admins = Set.copyOf(admins);
        this.enabled = enabled;
    }

    private boolean allowed(Jwt jwt) {
        if (!enabled || jwt == null || !"access".equals(tokens.extractTokenType(jwt))) return false;
        try {
            long uid = tokens.extractUserId(jwt);
            return uid > 0 && admins.contains(uid) && Long.toString(uid).equals(jwt.getSubject());
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    record Access(boolean allowed) {}

    @GetMapping("/access")
    ResponseEntity<Access> access(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Access(allowed(jwt)));
    }

    @GetMapping
    ResponseEntity<AiMonitor.Snapshot> snapshot(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(name = "minutes", defaultValue = "60") int minutes) {
        if (!allowed(jwt)) return ResponseEntity.status(jwt == null ? 401 : 403).cacheControl(CacheControl.noStore()).build();
        if (minutes != 15 && minutes != 60 && minutes != 1440)
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(monitor.snapshot(minutes));
    }
}

package com.tongji.llm.observe;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Getter
@Setter
@Component
@ConfigurationProperties("zhiguang.ai.policy")
public class AiPolicySettings {
    private BigDecimal dailyCny = new BigDecimal("10.00");
    private BigDecimal requestCny = new BigDecimal("0.35");
    private String ledger = ".local/ai-policy/daily-budget.log";
    private int maxCalls = 3;
    private int deadlineMs = 30000;
    private int quickFirstMs = 5000;
    private int lowFirstMs = 8500;
    private int firstMs = 17000;
    private int idleMs = 6000;
    private int failures = 3;
    private int windowMs = 30000;
    private int coolDownMs = 12000;
    private boolean routeSummaries = true;

    void validate() {
        if (dailyCny.signum() < 0 || requestCny.signum() < 0 || maxCalls < 1 || maxCalls > 10
                || deadlineMs < 1 || quickFirstMs < 1 || lowFirstMs < 1 || firstMs < 1 || idleMs < 1
                || failures < 1 || failures > 100 || windowMs < 1 || coolDownMs < 1) {
            throw new IllegalArgumentException("Invalid zhiguang.ai.policy settings");
        }
    }
}

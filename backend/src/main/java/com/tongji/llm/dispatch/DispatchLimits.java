package com.tongji.llm.dispatch;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("zhiguang.ai.dispatch")
@Getter @Setter
public class DispatchLimits {
    private int capacity = 6;
    // Borrow only idle operation seats. Keep the global, model and queue budgets unchanged.
    private int readerExtraSlots = 2;
    private int queueCapacity = 12;
    private int modelCapacity = 5;
    private int waitMs = 9000;
    private int modelWaitMs = 5500;
    private int agingMs = 1250;
    private int accountBurst = 6;
    private int accountPerMinute = 12;
    private int guestBurst = 3;
    private int guestPerMinute = 6;
    private int globalBurst = 24;
    private int globalPerMinute = 180;

    void validate() {
        if (readerExtraSlots < 0 || readerExtraSlots > 2 || capacity < 1 || capacity > 256 || queueCapacity < 0 || queueCapacity > 1024 ||
                modelCapacity < 1 || modelCapacity > 256 || waitMs < 1 || waitMs > 30000 ||
                modelWaitMs < 1 || modelWaitMs > 15000 || agingMs < 1 || accountBurst < 1 ||
                accountPerMinute < 1 || guestBurst < 1 || guestPerMinute < 1 ||
                globalBurst < 1 || globalPerMinute < 1) {
            throw new IllegalArgumentException("Invalid zhiguang.ai.dispatch limits");
        }
    }
}

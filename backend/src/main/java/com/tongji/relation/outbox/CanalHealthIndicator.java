package com.tongji.relation.outbox;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "canal.enabled", havingValue = "true")
public class CanalHealthIndicator implements HealthIndicator {
    private final CanalKafkaBridge bridge;

    @Override
    public Health health() {
        return bridge.isConnected() ? Health.up().build() : Health.down().build();
    }
}

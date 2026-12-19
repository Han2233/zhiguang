package com.tongji.llm.observe;

import java.math.BigDecimal;
import java.time.*;
import java.util.Set;

/** DeepSeek 2026-12-19. Integer hundredths of CNY per million tokens. */
record AiPricing(Set<String> holidays) {
    record Rate(String name, int hit, int miss, int output) {
        BigDecimal estimate(Integer in, Integer cached, Integer out) {
            if (in == null || out == null || cached == null || cached < 0 || in < cached || out < 0) return null;
            return BigDecimal.valueOf((long) cached * hit + (long) (in - cached) * miss + (long) out * output, 8);
        }
    }

    Rate rate(String model, Instant start) {
        var local = start.atZone(ZoneId.of("Asia/Shanghai"));
        int hour = local.getHour();
        boolean peak = local.getDayOfWeek().getValue() <= 5 && !holidays.contains(local.toLocalDate().toString())
                && ((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18));
        return switch (model == null ? "" : model) {
            case "deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp" ->
                    peak ? new Rate("flash_peak", 4, 200, 800) : new Rate("flash_offpeak", 2, 100, 400);
            case "deepseek-v4-pro" ->
                    peak ? new Rate("pro_peak", 30, 900, 2700) : new Rate("pro_offpeak", 15, 450, 1350);
            default -> null;
        };
    }
}

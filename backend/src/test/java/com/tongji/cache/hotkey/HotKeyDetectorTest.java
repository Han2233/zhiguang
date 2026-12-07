package com.tongji.cache.hotkey;

import com.tongji.cache.config.CacheProperties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class HotKeyDetectorTest {
    @Test
    void recordsConcurrentHitsOnTheSameKey() {
        HotKeyDetector detector = new HotKeyDetector(new CacheProperties());
        java.util.stream.IntStream.range(0, 10_000).parallel().forEach(i -> detector.record("home"));
        Assertions.assertEquals(10_000, detector.heat("home"));
    }

    @Test
    void slidingWindowLevelsAndTtl() {
        CacheProperties props = new CacheProperties();
        props.getHotkey().setWindowSeconds(30);
        props.getHotkey().setSegmentSeconds(10);
        props.getHotkey().setLevelLow(2);
        props.getHotkey().setLevelMedium(4);
        props.getHotkey().setLevelHigh(6);
        props.getHotkey().setExtendLowSeconds(10);
        props.getHotkey().setExtendMediumSeconds(20);
        props.getHotkey().setExtendHighSeconds(30);

        HotKeyDetector detector = new HotKeyDetector(props);

        String key = "k";
        detector.record(key);
        detector.record(key);
        Assertions.assertEquals(2, detector.heat(key));
        Assertions.assertEquals(HotKeyDetector.Level.LOW, detector.level(key));
        Assertions.assertEquals(70, detector.ttlForPublic(60, key));

        detector.record(key);
        detector.record(key);
        Assertions.assertEquals(4, detector.heat(key));
        Assertions.assertEquals(HotKeyDetector.Level.MEDIUM, detector.level(key));
        Assertions.assertEquals(80, detector.ttlForPublic(60, key));

        detector.record(key);
        detector.record(key);
        Assertions.assertEquals(6, detector.heat(key));
        Assertions.assertEquals(HotKeyDetector.Level.HIGH, detector.level(key));
        Assertions.assertEquals(90, detector.ttlForPublic(60, key));

        detector.rotate();
        detector.rotate();
        detector.rotate();
        Assertions.assertEquals(0, detector.heat(key));
    }
}


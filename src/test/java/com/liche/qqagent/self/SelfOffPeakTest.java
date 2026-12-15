package com.liche.qqagent.self;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DeepSeek 峰谷时段判断（2026-12-15 补的单测）：工作日 09-12 / 14-18 为峰时，周末全谷。 */
class SelfOffPeakTest {

    private static LocalDateTime at(int hour, int minute) {
        // 2026-12-15 是周二
        return LocalDateTime.of(2026, 12, 15, hour, minute);
    }

    @Test
    void weekdayPeakWindows() {
        assertTrue(SelfOffPeak.isPeak(at(9, 0)), "09:00 进入峰时");
        assertTrue(SelfOffPeak.isPeak(at(11, 59)));
        assertFalse(SelfOffPeak.isPeak(at(12, 0)), "12:00 离开峰时");
        assertFalse(SelfOffPeak.isPeak(at(13, 30)));
        assertTrue(SelfOffPeak.isPeak(at(14, 0)));
        assertTrue(SelfOffPeak.isPeak(at(17, 59)));
        assertFalse(SelfOffPeak.isPeak(at(18, 0)));
        assertFalse(SelfOffPeak.isPeak(at(8, 59)));
        assertFalse(SelfOffPeak.isPeak(at(22, 0)));
    }

    @Test
    void weekendIsNeverPeak() {
        assertFalse(SelfOffPeak.isPeak(LocalDateTime.of(2026, 12, 19, 10, 0)), "周六");
        assertFalse(SelfOffPeak.isPeak(LocalDateTime.of(2026, 12, 20, 15, 0)), "周日");
    }
}

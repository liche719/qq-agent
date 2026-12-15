package com.liche.qqagent.self;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FSRS 遗忘曲线与间隔反推（2026-12-15 补的单测，纯数学）。 */
class FsrsTest {

    @Test
    void retrievabilityStartsAtOneAndDecaysWithTime() {
        assertEquals(1.0, Fsrs.retrievability(0, 30, Fsrs.DEFAULT_DECAY), 1e-6);
        double fresh = Fsrs.retrievability(10, 30, Fsrs.DEFAULT_DECAY);
        double old = Fsrs.retrievability(60, 30, Fsrs.DEFAULT_DECAY);
        assertTrue(fresh < 1.0);
        assertTrue(old < fresh, "越久越记不住");
        // 30 天 / 强度 30 ≈ 默认目标保留率 0.9
        assertEquals(0.9, Fsrs.retrievability(30, 30, Fsrs.DEFAULT_DECAY), 0.01);
    }

    @Test
    void higherStabilityMeansLongerInterval() {
        double low = Fsrs.intervalDays(0.8, 10, Fsrs.DEFAULT_DECAY);
        double high = Fsrs.intervalDays(0.8, 40, Fsrs.DEFAULT_DECAY);
        assertTrue(high > low);
        assertTrue(low >= 1);
    }

    @Test
    void successGrowsStabilityAndFailureShrinksIt() {
        double grew = Fsrs.stabilityOnSuccess(10, 5);
        assertTrue(grew > 10);
        assertEquals(13.0, grew, 1e-6, "1 + (11-5)/20 = 1.3");

        assertEquals(5.0, Fsrs.stabilityOnFailure(10), 1e-6);
        assertEquals(0.5, Fsrs.stabilityOnFailure(0.1), 1e-6, "有下限");

        assertEquals(10.0, Fsrs.difficultyOnFailure(10), 1e-6, "难度封顶 10");
        assertEquals(4.0, Fsrs.difficultyOnFailure(3), 1e-6);
    }

    @Test
    void decayNormalizesPositiveAndZero() {
        assertEquals(-0.1542, Fsrs.decay(0.1542), 1e-9);
        assertEquals(Fsrs.DEFAULT_DECAY, Fsrs.decay(0), 1e-9);
        assertEquals(-0.2, Fsrs.decay(-0.2), 1e-9);
    }

    @Test
    void nextReviewAtIsInTheFuture() {
        LocalDateTime base = LocalDateTime.now().minusDays(1);
        LocalDateTime next = Fsrs.nextReviewAt(base, 5, Fsrs.DEFAULT_DECAY, 0.8);
        assertTrue(next.isAfter(base), "下次复查必须在基准时间之后");
        assertTrue(next.isAfter(base.plusMinutes(59)));
    }
}

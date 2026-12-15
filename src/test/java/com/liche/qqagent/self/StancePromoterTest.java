package com.liche.qqagent.self;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 倾向提升 / 修订判定（2026-12-15 补的单测）。
 *
 * <p>核心规矩：够门槛才 PROMOTE；已有倾向时只有「形成之后的新反例」够门槛才 REVISE（防翻烧饼）。
 */
class StancePromoterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 15, 12, 0);
    private static final StancePromoter.Params PARAMS =
            new StancePromoter.Params(4, 3, 2, 2.0, 30, -0.1542, 0.8);

    private static StancePromoter.Judge judge(long id, String direction, int daysAgo, String context) {
        return new StancePromoter.Judge(id, direction, NOW.minusDays(daysAgo), context);
    }

    private static List<StancePromoter.Judge> group(String direction, int daysAgoStart, int count) {
        List<StancePromoter.Judge> judges = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            judges.add(judge(i + 1, direction, daysAgoStart + i, "ctx-" + (i + 1)));
        }
        return judges;
    }

    @Test
    void promotesWhenEnoughSameDirectionEvidence() {
        StancePromoter.Decision decision =
                StancePromoter.evaluate(group("A", 1, 4), null, null, PARAMS, NOW);
        assertEquals(StancePromoter.Action.PROMOTE, decision.action());
        assertEquals("A", decision.direction());
        assertEquals(4, decision.evidenceCount());
        assertTrue(decision.score() >= PARAMS.threshold());
    }

    @Test
    void holdsWhenNotEnoughEvidence() {
        StancePromoter.Decision decision =
                StancePromoter.evaluate(group("A", 1, 3), null, null, PARAMS, NOW);
        assertEquals(StancePromoter.Action.HOLD, decision.action());
        assertTrue(decision.reason().contains("证据还不够"));
    }

    @Test
    void revisesOnlyWithFreshCounterEvidence() {
        List<StancePromoter.Judge> judges = new ArrayList<>(group("A", 6, 4)); // 旧倾向证据
        judges.addAll(group("B", 1, 4)); // 形成之后的新反例
        LocalDateTime activeSince = NOW.minusDays(5);

        StancePromoter.Decision decision =
                StancePromoter.evaluate(judges, "A", activeSince, PARAMS, NOW);

        assertEquals(StancePromoter.Action.REVISE, decision.action());
        assertEquals("B", decision.direction());
    }

    @Test
    void oldCounterEvidenceDoesNotFlipStance() {
        List<StancePromoter.Judge> judges = new ArrayList<>(group("A", 2, 4));
        judges.addAll(group("B", 5, 4)); // 全是 activeSince 之前的旧反例
        LocalDateTime activeSince = NOW.minusDays(1);

        StancePromoter.Decision decision =
                StancePromoter.evaluate(judges, "A", activeSince, PARAMS, NOW);

        assertEquals(StancePromoter.Action.HOLD, decision.action());
        assertEquals("A", decision.direction());
    }

    @Test
    void nullTimestampDoesNotCrashAndStillSorts() {
        List<StancePromoter.Judge> judges = new ArrayList<>();
        judges.add(new StancePromoter.Judge(1, "A", null, "ctx-null"));
        judges.addAll(group("A", 1, 3));

        StancePromoter.Decision decision = StancePromoter.evaluate(judges, null, null, PARAMS, NOW);
        assertEquals(StancePromoter.Action.PROMOTE, decision.action());
        assertTrue(decision.evidenceCount() == 4);
    }

    @Test
    void weightDecaysOverTime() {
        double fresh = StancePromoter.weight(NOW.minusDays(1), NOW, PARAMS);
        double old = StancePromoter.weight(NOW.minusDays(60), NOW, PARAMS);
        assertTrue(fresh > old);
        assertEquals(1.0, StancePromoter.weight(null, NOW, PARAMS), 1e-9);
    }
}

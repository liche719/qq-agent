package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 事实有效期过滤（2026-12-15）：召回只看 status 不看 validTo 是个真 bug。 */
class MemoryFactValidityTest {

    private static MemoryFact fact(String status, LocalDateTime validTo) {
        MemoryFact fact = new MemoryFact();
        fact.setStatus(status);
        fact.setValidTo(validTo);
        return fact;
    }

    @Test
    void activeAndUnexpiredIsUsable() {
        assertFalse(MemoryFactService.expiredOrInactive(
                fact(MemoryFact.STATUS_ACTIVE, null), LocalDateTime.now()));
        assertFalse(MemoryFactService.expiredOrInactive(
                fact(MemoryFact.STATUS_ACTIVE, LocalDateTime.now().plusDays(1)), LocalDateTime.now()));
    }

    @Test
    void activeButPastValidToIsNotUsable() {
        assertTrue(MemoryFactService.expiredOrInactive(
                fact(MemoryFact.STATUS_ACTIVE, LocalDateTime.now().minusMinutes(1)), LocalDateTime.now()),
                "validTo 已过期就不能再被召回");
    }

    @Test
    void supersededOrExpiredStatusIsNotUsable() {
        assertTrue(MemoryFactService.expiredOrInactive(
                fact(MemoryFact.STATUS_SUPERSEDED, null), LocalDateTime.now()));
        assertTrue(MemoryFactService.expiredOrInactive(
                fact(MemoryFact.STATUS_EXPIRED, null), LocalDateTime.now()));
        assertTrue(MemoryFactService.expiredOrInactive(null, LocalDateTime.now()));
    }
}

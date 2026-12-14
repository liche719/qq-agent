package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 事实层过期判定（2026-12-15）。 */
class MemoryFactMaintenanceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);

    private static MemoryFact fact(String subject, String predicate, String object) {
        MemoryFact fact = new MemoryFact();
        fact.setSubject(subject);
        fact.setPredicate(predicate);
        fact.setObject(object);
        return fact;
    }

    @Test
    void relativeTimeSubjectsAreStale() {
        assertNotNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("学期·当前周次", "周次", "第八周（2026-10-19至2026-10-25）"), TODAY));
        assertNotNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("下周·这节课·考试", "地点", "8B307"), TODAY));
        assertNotNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("11周开始·周五下午·课", "节次", "第7-8节"), TODAY));
    }

    @Test
    void pastAsOfDatesAreStale() {
        assertNotNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("恩儿近况", "动态", "和别人去旅游并发朋友圈（截至2026-10-31）"), TODAY));
    }

    @Test
    void pastDateUnderUpdatePredicateIsStale() {
        assertNotNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("原神下半卡池", "更新时间", "2026-11-01 18:00"), TODAY));
    }

    @Test
    void historicalStartDatesAreNotStale() {
        // 生产审计发现的误判："实习 2026-11-05 开始"过了那天依然为真
        assertNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("实习备战投简历目标", "开始日期", "2026-11-05"), TODAY));
    }

    @Test
    void normalStableFactsAreNotStale() {
        assertNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("周二晚上·课", "教室", "8B304,8B305"), TODAY));
        assertNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("用户简历", "项目数量", "3"), TODAY));
        // 未来的截至时间不算过期
        assertNull(MemoryFactMaintenanceService.timeBoundReason(
                fact("项目", "截止", "截至2026-12-31"), TODAY));
    }
}

package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 事实层清理算法（2026-12-15）：合并同规范 subject、过期置 EXPIRED。
 *
 * <p>此前只测了纯函数 {@code timeBoundReason}；真正会改数据的两个方法没有测试。
 * 这里用 mock 仓库把"干跑不写库、合并后改名、同 predicate 冲突保留最新、过期标 EXPIRED"钉住。
 */
class MemoryFactMaintenanceServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.now();

    private static MemoryFact active(long id, String subject, String predicate, String object,
                                     LocalDateTime updatedAt) {
        MemoryFact fact = new MemoryFact();
        fact.setId(id);
        fact.setStatus(MemoryFact.STATUS_ACTIVE);
        fact.setSubject(subject);
        fact.setPredicate(predicate);
        fact.setObject(object);
        fact.setUpdatedAt(updatedAt);
        return fact;
    }

    @Test
    void mergeDryRunReportsWithoutWriting() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact stale = active(1, "周五·课", "教室", "6f404", NOW.minusDays(10));
        MemoryFact fresh = active(2, "周五课", "课程", "嵌入式", NOW.minusDays(1));
        when(repository.findAll()).thenReturn(List.of(stale, fresh));
        MemoryFactMaintenanceService service = new MemoryFactMaintenanceService(repository);

        Map<String, Object> result = service.mergeDuplicateSubjects(false);

        assertEquals(false, result.get("applied"));
        assertEquals(1, result.get("rowsRenamed"));
        verify(repository, never()).saveAll(any());
        assertEquals("周五·课", stale.getSubject(), "dry-run 不能改内存里的对象");
    }

    @Test
    void mergeRenamesSubjectAndKeepsNewestOnPredicateConflict() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact older = active(1, "周五·课", "教室", "6f404", NOW.minusDays(10));
        MemoryFact newer = active(2, "周五课", "教室", "6f405", NOW.minusDays(1));
        when(repository.findAll()).thenReturn(List.of(older, newer));
        MemoryFactMaintenanceService service = new MemoryFactMaintenanceService(repository);

        Map<String, Object> result = service.mergeDuplicateSubjects(true);

        assertEquals(true, result.get("applied"));
        assertEquals("周五课", older.getSubject());
        assertEquals("周五课", newer.getSubject());
        assertEquals(MemoryFact.STATUS_SUPERSEDED, older.getStatus(), "同 predicate 冲突保留最新");
        assertEquals(2L, older.getSupersededBy());
        assertEquals(MemoryFact.STATUS_ACTIVE, newer.getStatus());
        verify(repository).saveAll(List.of(older, newer));
    }

    @Test
    void expireByValidToMarksOnlyPastFactsExpired() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact expired = active(1, "第一节课·教室", "教室", "9B201", NOW.minusDays(30));
        expired.setValidTo(NOW.minusDays(1));
        MemoryFact stillValid = active(2, "周二晚上·课", "教室", "8B304", NOW.minusDays(30));
        stillValid.setValidTo(NOW.plusDays(30));
        when(repository.findAll()).thenReturn(List.of(expired, stillValid));
        MemoryFactMaintenanceService service = new MemoryFactMaintenanceService(repository);

        Map<String, Object> result = service.expireByValidTo(true);

        assertEquals(List.of(1L), result.get("expiredIds"));
        assertEquals(MemoryFact.STATUS_EXPIRED, expired.getStatus());
        assertEquals(MemoryFact.STATUS_ACTIVE, stillValid.getStatus());
        verify(repository).save(expired);
        verify(repository, never()).save(stillValid);
    }

    @Test
    void expireTimeBoundMarksRelativeTimeSubjectsExpired() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact stale = active(1, "学期·当前周次", "周次", "第八周", NOW.minusDays(30));
        MemoryFact normal = active(2, "周二晚上·课", "教室", "8B304", NOW.minusDays(30));
        when(repository.findAll()).thenReturn(List.of(stale, normal));
        MemoryFactMaintenanceService service = new MemoryFactMaintenanceService(repository);

        Map<String, Object> result = service.expireTimeBound(true);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> expired = (List<Map<String, Object>>) result.get("expired");
        assertEquals(1, expired.size());
        assertEquals(MemoryFact.STATUS_EXPIRED, stale.getStatus());
        assertEquals(MemoryFact.STATUS_ACTIVE, normal.getStatus());
        verify(repository).save(stale);
    }

    @Test
    void auditReportsDuplicatesAndOrphans() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact a1 = active(1, "周五·课", "教室", "6f404", NOW.minusDays(10));
        MemoryFact a2 = active(2, "周五课", "课程", "嵌入式", NOW.minusDays(1));
        MemoryFact orphan = active(3, "周三·Java课", "教室", "6f304", NOW.minusDays(20));
        orphan.setStatus(MemoryFact.STATUS_SUPERSEDED);
        when(repository.findAll()).thenReturn(List.of(a1, a2, orphan));
        MemoryFactMaintenanceService service = new MemoryFactMaintenanceService(repository);

        Map<String, Object> audit = service.audit();

        assertTrue(audit.get("activeFacts") instanceof Number);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> duplicates = (List<Map<String, Object>>) audit.get("duplicateSubjects");
        assertEquals(1, duplicates.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> orphans = (List<Map<String, Object>>) audit.get("orphanSubjects");
        assertEquals(1, orphans.size());
    }
}

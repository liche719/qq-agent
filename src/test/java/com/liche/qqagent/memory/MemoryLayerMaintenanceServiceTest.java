package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 画像/经历/任务三层体检与修复（2026-12-15）。
 *
 * <p>对应生产里发现的问题：62/66 ACTIVE TASK 没有 valid_until（永不过期）、
 * 老 TASK 与 PROFILE 冲突且仍被注入、EXPERIENCE 有 5 份近似重复。
 */
class MemoryLayerMaintenanceServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.now();

    private static Memory mem(long id, String kind, String content, MemoryStatus status,
                              LocalDateTime created, LocalDateTime updated, LocalDateTime validUntil) {
        Memory memory = new Memory("u1", kind, content);
        memory.setId(id);
        memory.setStatus(status.name());
        memory.setCreatedAt(created);
        memory.setUpdatedAt(updated);
        memory.setValidUntil(validUntil);
        return memory;
    }

    private static MemoryContentSimilarity noDuplicates() {
        MemoryContentSimilarity similarity = mock(MemoryContentSimilarity.class);
        when(similarity.isDuplicate(anyString(), anyString())).thenReturn(false);
        return similarity;
    }

    @Test
    void auditFindsMissingValidityStaleTasksAndDuplicateExperiences() {
        MemoryRepository repository = mock(MemoryRepository.class);
        Memory taskMissing = mem(1, Memory.KIND_TASK, "老任务没有有效期", MemoryStatus.ACTIVE,
                NOW.minusDays(120), NOW.minusDays(90), null);
        Memory taskRecent = mem(2, Memory.KIND_TASK, "新任务", MemoryStatus.ACTIVE,
                NOW.minusDays(2), NOW.minusDays(2), NOW.plusDays(178));
        Memory profileNoCategory = mem(3, Memory.KIND_PROFILE, "画像没分类", MemoryStatus.ACTIVE,
                NOW.minusDays(1), NOW.minusDays(1), null);
        Memory expNew = mem(4, Memory.KIND_EXPERIENCE, "同一段经历（新）", MemoryStatus.ACTIVE,
                NOW.minusDays(1), NOW.minusDays(1), null);
        Memory expOld = mem(5, Memory.KIND_EXPERIENCE, "同一段经历（旧）", MemoryStatus.ACTIVE,
                NOW.minusDays(5), NOW.minusDays(5), null);
        MemoryContentSimilarity similarity = noDuplicates();
        when(similarity.isDuplicate("同一段经历（新）", "同一段经历（旧）")).thenReturn(true);
        when(repository.findAll()).thenReturn(List.of(taskMissing, taskRecent, profileNoCategory, expNew, expOld));
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, similarity,
                mock(MemoryChangeLogRepository.class));

        Map<String, Object> audit = service.audit();

        assertEquals(1L, audit.get("profileWithoutCategory"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> missing = (List<Map<String, Object>>) audit.get("taskWithoutValidUntil");
        assertEquals(1, missing.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stale = (List<Map<String, Object>>) audit.get("staleTasks");
        assertEquals(1, stale.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dups = (List<Map<String, Object>>) audit.get("experienceDuplicateGroups");
        assertEquals(1, dups.size());
    }

    @Test
    void backfillTaskValidityDryRunDoesNotWriteAndApplySetsTtlWithoutTouchingUpdatedAt() {
        MemoryRepository repository = mock(MemoryRepository.class);
        Memory old = mem(1, Memory.KIND_TASK, "老任务", MemoryStatus.ACTIVE,
                NOW.minusDays(100), NOW.minusDays(80), null);
        Memory withValidity = mem(2, Memory.KIND_TASK, "已有有效期", MemoryStatus.ACTIVE,
                NOW.minusDays(10), NOW.minusDays(10), NOW.plusDays(100));
        when(repository.findAll()).thenReturn(List.of(old, withValidity));
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, noDuplicates(),
                mock(MemoryChangeLogRepository.class));

        service.backfillTaskValidity(false);
        verify(repository, never()).save(any());

        Map<String, Object> result = service.backfillTaskValidity(true);
        assertEquals(1, result.get("count"));
        assertEquals(old.getCreatedAt().plusDays(180), old.getValidUntil());
        assertEquals(NOW.minusDays(80), old.getUpdatedAt(), "补有效期不能刷新 updatedAt");
        assertTrue(withValidity.getValidUntil().isAfter(NOW));
        verify(repository).save(old);
        verify(repository, never()).save(withValidity);
    }

    @Test
    void expireStaleTasksMarksOnlyOldTasksExpiredAndLogsChange() {
        MemoryRepository repository = mock(MemoryRepository.class);
        MemoryChangeLogRepository changeLogs = mock(MemoryChangeLogRepository.class);
        Memory old = mem(1, Memory.KIND_TASK, "8 月的一次性任务", MemoryStatus.ACTIVE,
                NOW.minusDays(100), NOW.minusDays(90), null);
        Memory recent = mem(2, Memory.KIND_TASK, "昨天的任务", MemoryStatus.ACTIVE,
                NOW.minusDays(1), NOW.minusDays(1), null);
        when(repository.findAll()).thenReturn(List.of(old, recent));
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, noDuplicates(), changeLogs);

        service.expireStaleTasks(false);
        verify(repository, never()).save(any());

        Map<String, Object> result = service.expireStaleTasks(true);
        assertEquals(MemoryStatus.EXPIRED.name(), old.getStatus());
        assertEquals(MemoryStatus.ACTIVE.name(), recent.getStatus());
        assertEquals(1, result.get("expired"));
        verify(repository).save(old);
        verify(repository, never()).save(recent);
        verify(changeLogs).save(any(MemoryChangeLog.class));
    }

    @Test
    void dedupeExperiencesKeepsNewestAndSupersedesOlderDuplicates() {
        MemoryRepository repository = mock(MemoryRepository.class);
        MemoryChangeLogRepository changeLogs = mock(MemoryChangeLogRepository.class);
        Memory newer = mem(4, Memory.KIND_EXPERIENCE, "同一段经历（新）", MemoryStatus.ACTIVE,
                NOW.minusDays(1), NOW.minusDays(1), null);
        Memory older = mem(5, Memory.KIND_EXPERIENCE, "同一段经历（旧）", MemoryStatus.ACTIVE,
                NOW.minusDays(5), NOW.minusDays(5), null);
        when(repository.findAll()).thenReturn(List.of(newer, older));
        MemoryContentSimilarity similarity = noDuplicates();
        when(similarity.isDuplicate("同一段经历（新）", "同一段经历（旧）")).thenReturn(true);
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, similarity, changeLogs);

        service.dedupeExperiences(false);
        verify(repository, never()).save(any());

        Map<String, Object> result = service.dedupeExperiences(true);
        assertEquals(MemoryStatus.ACTIVE.name(), newer.getStatus());
        assertEquals(MemoryStatus.SUPERSEDED.name(), older.getStatus());
        assertEquals(4L, older.getSupersededById());
        assertEquals(1, result.get("superseded"));
        verify(repository).save(older);
        verify(repository, never()).save(newer);
        verify(changeLogs).save(any(MemoryChangeLog.class));
    }

    @Test
    void expireTasksByIdsOnlyTouchesGivenActiveTasks() {
        MemoryRepository repository = mock(MemoryRepository.class);
        MemoryChangeLogRepository changeLogs = mock(MemoryChangeLogRepository.class);
        Memory keep = mem(10, Memory.KIND_TASK, "要保留的", MemoryStatus.ACTIVE,
                NOW.minusDays(100), NOW.minusDays(90), null);
        Memory drop = mem(11, Memory.KIND_TASK, "要过期的", MemoryStatus.ACTIVE,
                NOW.minusDays(100), NOW.minusDays(90), null);
        when(repository.findAll()).thenReturn(List.of(keep, drop));
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, noDuplicates(), changeLogs);

        service.expireTasksByIds(false, List.of(11L));
        verify(repository, never()).save(any());

        Map<String, Object> result = service.expireTasksByIds(true, List.of(11L));
        assertEquals(MemoryStatus.EXPIRED.name(), drop.getStatus());
        assertEquals(MemoryStatus.ACTIVE.name(), keep.getStatus());
        assertEquals(1, result.get("expired"));
        verify(repository).save(drop);
        verify(repository, never()).save(keep);
        verify(changeLogs).save(any(MemoryChangeLog.class));

        Map<String, Object> empty = service.expireTasksByIds(true, List.of());
        assertEquals(0, empty.get("count"));
    }

    @Test
    void noDuplicatesWhenSimilaritySaysNo() {
        MemoryRepository repository = mock(MemoryRepository.class);
        Memory a = mem(1, Memory.KIND_EXPERIENCE, "经历甲", MemoryStatus.ACTIVE,
                NOW.minusDays(1), NOW.minusDays(1), null);
        Memory b = mem(2, Memory.KIND_EXPERIENCE, "经历乙", MemoryStatus.ACTIVE,
                NOW.minusDays(2), NOW.minusDays(2), null);
        when(repository.findAll()).thenReturn(List.of(a, b));
        MemoryLayerMaintenanceService service = new MemoryLayerMaintenanceService(repository, noDuplicates(),
                mock(MemoryChangeLogRepository.class));

        Map<String, Object> result = service.dedupeExperiences(true);

        @SuppressWarnings("unchecked")
        List<?> groups = (List<?>) result.get("groups");
        assertTrue(groups.isEmpty());
        assertNull(b.getSupersededById());
    }
}

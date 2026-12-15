package com.liche.qqagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.user.UserProfileRepository;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 记忆周报 + 整理建议（2026-12-15）。
 *
 * <p>重点钉住：提示词带编号与类型、解析时过滤越界/重复编号、摘要口径正确、
 * 应用建议只动建议里列出的条目（重复经历 SUPERSEDED、TASK→PROFILE）、同一期只应用一次。
 */
class MemoryWeeklyServiceTest {

    private static Memory memory(long id, String userId, String kind, String content) {
        Memory m = new Memory(userId, kind, content);
        m.setId(id);
        m.setStatus(MemoryStatus.ACTIVE.name());
        return m;
    }

    private static MemoryWeeklyService service(MemoryFactMaintenanceService facts,
                                               MemoryLayerMaintenanceService layers,
                                               MemoryRepository memoryRepository,
                                               MemoryChangeLogRepository changeLogs,
                                               MemoryWeeklyReportRepository reports,
                                               ChatModel chatModel, AlertProperties alerts) {
        return new MemoryWeeklyService(facts, layers, memoryRepository, changeLogs, reports, chatModel,
                new ObjectMapper(), alerts, mock(UserProfileRepository.class), List.of());
    }

    private static MemoryFactMaintenanceService facts() {
        MemoryFactMaintenanceService facts = mock(MemoryFactMaintenanceService.class);
        Map<String, Object> audit = new java.util.LinkedHashMap<>();
        audit.put("activeFacts", 41);
        audit.put("duplicateSubjects", List.of());
        audit.put("validToExpiredButActive", List.of());
        audit.put("timeBoundActive", List.of());
        audit.put("orphanSubjects", List.of(Map.of("subject", "x")));
        when(facts.audit()).thenReturn(audit);
        return facts;
    }

    private static MemoryLayerMaintenanceService layers() {
        MemoryLayerMaintenanceService layers = mock(MemoryLayerMaintenanceService.class);
        Map<String, Object> audit = new java.util.LinkedHashMap<>();
        audit.put("activeByKind", Map.of("TASK", 35));
        audit.put("profileWithoutCategory", 0);
        audit.put("taskWithoutValidUntil", List.of());
        audit.put("staleTasks", List.of(Map.of("id", 1)));
        audit.put("experienceDuplicateGroups", List.of());
        when(layers.audit()).thenReturn(audit);
        return layers;
    }

    @Test
    void promptListsExperiencesAndTasksWithIds() {
        MemoryWeeklyService svc = service(facts(), layers(), mock(MemoryRepository.class),
                mock(MemoryChangeLogRepository.class), mock(MemoryWeeklyReportRepository.class),
                mock(ChatModel.class), mock(AlertProperties.class));
        String prompt = svc.buildPrompt(
                List.of(memory(1, "u1", Memory.KIND_EXPERIENCE, "一段经历")),
                List.of(memory(2, "u1", Memory.KIND_TASK, "一个任务")));
        assertTrue(prompt.contains("E1: 一段经历"));
        assertTrue(prompt.contains("T2: 一个任务"));
        assertTrue(prompt.contains("duplicateGroups"));
        assertTrue(prompt.contains("promoteToProfile"));
    }

    @Test
    void parseProposalsKeepsOnlyValidIdsAndDropsOverlaps() {
        MemoryWeeklyService svc = service(facts(), layers(), mock(MemoryRepository.class),
                mock(MemoryChangeLogRepository.class), mock(MemoryWeeklyReportRepository.class),
                mock(ChatModel.class), mock(AlertProperties.class));
        List<Memory> experiences = List.of(
                memory(1, "u1", Memory.KIND_EXPERIENCE, "甲"),
                memory(2, "u1", Memory.KIND_EXPERIENCE, "甲重复"));
        List<Memory> tasks = List.of(memory(3, "u1", Memory.KIND_TASK, "任务"));

        String raw = "```json\n" + """
                {"duplicateGroups":[
                  {"keep":1,"drop":[2, 999],"reason":"重复"},
                  {"keep":1,"drop":[2],"reason":"重复出现"},
                  {"keep":999,"drop":[1],"reason":"越界"}
                ],"promoteToProfile":[{"id":3,"reason":"长期偏好"},{"id":888,"reason":"不存在"},{"id":1,"reason":"不是任务"}]}
                """ + "\n```";
        Map<String, Object> parsed = svc.parseProposals(raw, experiences, tasks);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) parsed.get("duplicateGroups");
        assertEquals(1, groups.size());
        assertEquals(1L, groups.get(0).get("keep"));
        assertEquals(List.of(2L), groups.get(0).get("drop"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> promotes = (List<Map<String, Object>>) parsed.get("promoteToProfile");
        assertEquals(1, promotes.size());
        assertEquals(3L, promotes.get(0).get("id"));
    }

    @Test
    void generateDryRunBuildsSummaryAndPersistsRow() {
        MemoryFactMaintenanceService facts = facts();
        MemoryLayerMaintenanceService layers = layers();
        MemoryRepository repo = mock(MemoryRepository.class);
        when(repo.findByUserIdAndKindOrderByUpdatedAtDesc("u1", Memory.KIND_EXPERIENCE))
                .thenReturn(List.of(memory(1, "u1", Memory.KIND_EXPERIENCE, "经历甲"),
                        memory(2, "u1", Memory.KIND_EXPERIENCE, "经历甲（重复）")));
        when(repo.findByUserIdAndKindOrderByUpdatedAtDesc("u1", Memory.KIND_TASK))
                .thenReturn(List.of(memory(3, "u1", Memory.KIND_TASK, "长期偏好")));
        MemoryChangeLogRepository changeLogs = mock(MemoryChangeLogRepository.class);
        when(changeLogs.findByUserIdOrderByCreatedAtDesc(eq("u1"), any())).thenReturn(List.of(
                new MemoryChangeLog("u1", "ADD", "memory", 1L, null, "x", "r", "AUTO"),
                new MemoryChangeLog("u1", "SUPERSEDE", "memory", 2L, "a", "b", "r", "AUTO")));
        MemoryWeeklyReportRepository reports = mock(MemoryWeeklyReportRepository.class);
        when(reports.save(any(MemoryWeeklyReport.class))).thenAnswer(invocation -> {
            MemoryWeeklyReport row = invocation.getArgument(0);
            row.setId(1L);
            return row;
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(anyString())).thenReturn(
                "{\"duplicateGroups\":[{\"keep\":1,\"drop\":[2],\"reason\":\"重复\"}],"
                        + "\"promoteToProfile\":[{\"id\":3,\"reason\":\"长期偏好\"}]}");
        MemoryWeeklyService svc = service(facts, layers, repo, changeLogs, reports, chatModel,
                mock(AlertProperties.class));

        Map<String, Object> report = svc.generateDryRun("u1", true);

        String summary = String.valueOf(report.get("summary"));
        assertTrue(summary.contains("本周记忆周报"), summary);
        assertTrue(summary.contains("合并重复经历 1 组"), summary);
        assertTrue(summary.contains("晋升长期画像 1 条"), summary);
        assertTrue(summary.contains("有效 41 条"), summary);
        assertEquals(1L, report.get("reportId"));
        verify(reports).save(any(MemoryWeeklyReport.class));
    }

    @Test
    void applyLatestMergesDuplicatesAndPromotesTasksOnce() {
        MemoryRepository repo = mock(MemoryRepository.class);
        MemoryChangeLogRepository changeLogs = mock(MemoryChangeLogRepository.class);
        MemoryWeeklyReportRepository reports = mock(MemoryWeeklyReportRepository.class);
        Memory keep = memory(10, "u1", Memory.KIND_EXPERIENCE, "保留的经历");
        Memory drop = memory(11, "u1", Memory.KIND_EXPERIENCE, "重复的经历");
        Memory task = memory(20, "u1", Memory.KIND_TASK, "用户偏好简洁");
        when(repo.findById(10L)).thenReturn(java.util.Optional.of(keep));
        when(repo.findById(11L)).thenReturn(java.util.Optional.of(drop));
        when(repo.findById(20L)).thenReturn(java.util.Optional.of(task));

        MemoryWeeklyReport row = new MemoryWeeklyReport();
        row.setId(5L);
        row.setUserId("u1");
        row.setReportJson("{\"suggestions\":{\"duplicateGroups\":[{\"keep\":10,\"drop\":[11]}],"
                + "\"promoteToProfile\":[{\"id\":20,\"reason\":\"长期偏好\"}]}}");
        when(reports.findTopByUserIdOrderByCreatedAtDesc("u1")).thenReturn(java.util.Optional.of(row));

        MemoryWeeklyService svc = service(facts(), layers(), repo, changeLogs, reports,
                mock(ChatModel.class), mock(AlertProperties.class));

        Map<String, Object> result = svc.applyLatest("u1");

        assertEquals(1, result.get("merged"));
        assertEquals(1, result.get("promoted"));
        assertEquals(MemoryStatus.SUPERSEDED.name(), drop.getStatus());
        assertEquals(10L, drop.getSupersededById());
        assertEquals(Memory.KIND_PROFILE, task.getKind());
        assertTrue(task.isAlwaysInject());
        assertNotNull(row.getAppliedAt());
        verify(changeLogs, org.mockito.Mockito.times(2)).save(any(MemoryChangeLog.class));
        verify(repo).save(drop);
        verify(repo).save(task);

        // 同一期只应用一次
        Map<String, Object> again = svc.applyLatest("u1");
        assertEquals(0, again.get("merged"));
        assertTrue(String.valueOf(again.get("message")).contains("已经应用过"));
    }

    @Test
    void weeklyRunSkipsWhenOwnerIsMissing() {
        AlertProperties alerts = mock(AlertProperties.class);
        when(alerts.getQqOpenid()).thenReturn("");
        ChatModel chatModel = mock(ChatModel.class);
        MemoryWeeklyService svc = service(facts(), layers(), mock(MemoryRepository.class),
                mock(MemoryChangeLogRepository.class), mock(MemoryWeeklyReportRepository.class),
                chatModel, alerts);
        svc.weeklyRun();
        verify(chatModel, never()).chat(anyString());
    }
}

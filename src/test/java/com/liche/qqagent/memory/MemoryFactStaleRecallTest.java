package com.liche.qqagent.memory;

import com.liche.qqagent.tool.ToolBusinessResult;
import com.liche.qqagent.tool.ToolStatusService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「以前记过但已过期/被取代」的提示（2026-12-15）。
 *
 * <p>调研发现：用户问 Java 课上哪时，库里只剩被取代的旧教室 6f304，工具只能回"没记过"。
 * 现在空结果会附带旧记录（明确标注不能当现状），让模型能确认"以前是 6f304，现在还作数吗"。
 */
class MemoryFactStaleRecallTest {

    private static MemoryFact fact(long id, String subject, String predicate, String object, String status) {
        MemoryFact fact = new MemoryFact();
        fact.setId(id);
        fact.setSubject(subject);
        fact.setPredicate(predicate);
        fact.setObject(object);
        fact.setContent(subject + " 的 " + predicate + " 是 " + object);
        fact.setStatus(status);
        fact.setUpdatedAt(LocalDateTime.now());
        return fact;
    }

    @Test
    void staleRecallOnlyReturnsSupersededOrExpiredMatches() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFact superseded = fact(6, "周三·Java课", "教室", "6f304", MemoryFact.STATUS_SUPERSEDED);
        MemoryFact active = fact(10, "周二晚上·课", "教室", "8B304", MemoryFact.STATUS_ACTIVE);
        MemoryFact unrelated = fact(4, "原神版本", "状态", "准备大结局", MemoryFact.STATUS_EXPIRED);
        when(repository.findByUserIdOrderByUpdatedAtDesc(eq("u1"), any()))
                .thenReturn(List.of(superseded, active, unrelated));
        MemoryFactService service = new MemoryFactService(repository, null, null, null, null, null, 6, 0.5);

        List<MemoryFact> stale = service.recallStaleFacts("u1", " java课 在哪", 3);

        assertEquals(1, stale.size());
        assertEquals("周三·Java课", stale.get(0).getSubject());
    }

    @Test
    void staleRecallRespectsLimitAndBlankQuery() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        when(repository.findByUserIdOrderByUpdatedAtDesc(eq("u1"), any())).thenReturn(List.of(
                fact(6, "周三·Java课", "教室", "6f304", MemoryFact.STATUS_SUPERSEDED),
                fact(13, "周三·Java课", "需带物品", "笔记本电脑", MemoryFact.STATUS_SUPERSEDED)));
        MemoryFactService service = new MemoryFactService(repository, null, null, null, null, null, 6, 0.5);

        assertEquals(1, service.recallStaleFacts("u1", "java课", 1).size());
        assertTrue(service.recallStaleFacts("u1", "   ", 3).isEmpty());
        assertTrue(service.recallStaleFacts("", "java课", 3).isEmpty());
    }

    @Test
    void toolAppendsExpiredHintWhenNoActiveFactFound() {
        MemoryFactService factService = mock(MemoryFactService.class);
        ToolStatusService statusService = mock(ToolStatusService.class);
        when(statusService.requireCurrentUserId()).thenReturn("u1");
        when(factService.recallFacts(eq("u1"), eq("java课在哪"), any(Integer.class), any(Double.class)))
                .thenReturn(List.of());
        when(factService.activeFacts("u1", 5)).thenReturn(List.of());
        when(factService.recallStaleFacts("u1", "java课在哪", 3))
                .thenReturn(List.of(fact(6, "周三·Java课", "教室", "6f304", MemoryFact.STATUS_SUPERSEDED)));
        MemoryFactTool tool = new MemoryFactTool(factService, mock(MemoryExtractionRunRepository.class),
                statusService, 8, 0.3);

        ToolBusinessResult result = tool.recallMemoryFacts("java课在哪");

        assertTrue(result.successful());
        assertTrue(result.content().contains("以前记过"), result.content());
        assertTrue(result.content().contains("6f304"));
        assertTrue(result.content().contains("已被取代"));
        assertTrue(result.content().contains("不能当现状"), "必须明确禁止把旧值当现状");
        assertFalse(result.content().contains("真的还没有"), "有旧记录时不能同时说'真的还没有'");
    }

    @Test
    void toolDoesNotMentionStaleSectionWhenNothingHistorical() {
        MemoryFactService factService = mock(MemoryFactService.class);
        ToolStatusService statusService = mock(ToolStatusService.class);
        when(statusService.requireCurrentUserId()).thenReturn("u1");
        when(factService.recallFacts(eq("u1"), eq("java课在哪"), any(Integer.class), any(Double.class)))
                .thenReturn(List.of());
        when(factService.activeFacts("u1", 5)).thenReturn(List.of());
        when(factService.recallStaleFacts("u1", "java课在哪", 3)).thenReturn(List.of());
        MemoryFactTool tool = new MemoryFactTool(factService, mock(MemoryExtractionRunRepository.class),
                statusService, 8, 0.3);

        ToolBusinessResult result = tool.recallMemoryFacts("java课在哪");

        assertTrue(result.successful());
        assertFalse(result.content().contains("以前记过"));
    }
}

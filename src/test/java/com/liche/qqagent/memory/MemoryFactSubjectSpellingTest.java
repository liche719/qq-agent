package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 写入时沿用已有 subject 拼法（2026-12-15）。
 *
 * <p>生产库里 25 个 ACTIVE subject 有 15 个没有实体记录；老写法带分隔符（"周二晚上·课"）。
 * 新写入经 canonicalize 会变成"周二晚上课"——若不复用现有拼法，同一件事会出现两条 ACTIVE。
 */
class MemoryFactSubjectSpellingTest {

    private static MemoryFact active(String subject) {
        MemoryFact fact = new MemoryFact();
        fact.setSubject(subject);
        fact.setStatus(MemoryFact.STATUS_ACTIVE);
        return fact;
    }

    @Test
    void reusesExistingSpellingForSameNormalizedSubject() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        when(repository.findByUserIdAndStatusOrderByUpdatedAtDesc("u1", MemoryFact.STATUS_ACTIVE))
                .thenReturn(List.of(active("周二晚上·课")));
        MemoryFactService service = new MemoryFactService(repository, null, null, null, null, null, 6, 0.5);

        // canonicalize 后的写法（去掉了分隔符）也要认回老写法
        assertEquals("周二晚上·课", service.reuseExistingSpelling("u1", "周二晚上课"));
        assertEquals("周二晚上·课", service.reuseExistingSpelling("u1", "周二晚上·课"));
    }

    @Test
    void keepsNewSubjectWhenNothingMatches() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        when(repository.findByUserIdAndStatusOrderByUpdatedAtDesc("u1", MemoryFact.STATUS_ACTIVE))
                .thenReturn(List.of(active("Python课")));
        MemoryFactService service = new MemoryFactService(repository, null, null, null, null, null, 6, 0.5);

        assertEquals("Java课", service.reuseExistingSpelling("u1", "Java课"));
    }

    @Test
    void blankInputsPassThrough() {
        MemoryFactRepository repository = mock(MemoryFactRepository.class);
        MemoryFactService service = new MemoryFactService(repository, null, null, null, null, null, 6, 0.5);
        assertEquals("主题", service.reuseExistingSpelling("", "主题"));
        assertEquals(null, service.reuseExistingSpelling("u1", null));
    }
}

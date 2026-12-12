package com.liche.qqagent.agent;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工具装配的解锁合并规则（2026-12-11）。 */
class ToolsetAssemblerTest {

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
    }

    @Test
    void unlockedToolsAreMergedBackWhenTheyAreVisible() {
        List<ToolSpecification> all = List.of(spec("searchWeb"), spec("createScheduledTask"));
        List<ToolSpecification> base = List.of(spec("searchWeb"));

        List<ToolSpecification> merged = ToolsetAssembler.mergeUnlocked(
                all, base, Set.of(), Set.of("createScheduledTask"));

        assertEquals(List.of("searchWeb", "createScheduledTask"),
                merged.stream().map(ToolSpecification::name).toList());
    }

    /**
     * 回归：解锁不能绕过可见性规则。
     *
     * <p>原来的实现直接遍历 all 并把 unlocked 的名字加回去，于是被规则藏掉的工具（设备节点离线时的
     * listDir）只要模型调一次 discoverTools 就会重新出现——离线节点又变回"注定超时的工具"。
     */
    @Test
    void unlockedToolsHiddenByVisibilityRulesStayHidden() {
        List<ToolSpecification> all = List.of(spec("searchWeb"), spec("listDir"));
        List<ToolSpecification> base = List.of(spec("searchWeb"));

        List<ToolSpecification> merged = ToolsetAssembler.mergeUnlocked(
                all, base, Set.of("listDir"), Set.of("listDir"));

        assertEquals(List.of("searchWeb"), merged.stream().map(ToolSpecification::name).toList());
    }

    @Test
    void nothingUnlockedLeavesTheBaseUntouched() {
        List<ToolSpecification> all = List.of(spec("searchWeb"), spec("listDir"));
        List<ToolSpecification> base = List.of(spec("searchWeb"));

        assertTrue(ToolsetAssembler.mergeUnlocked(all, base, Set.of(), Set.of()) == base);
    }
}

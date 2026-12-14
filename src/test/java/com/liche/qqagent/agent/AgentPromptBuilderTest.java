package com.liche.qqagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 系统提示词的不变量（2026-12-14）。
 *
 * <p><b>为什么要有这个测试</b>：提示词曾经长成 33 条编号规则 / 4817 字符的"补丁楼"，
 * 每次踩坑加一条，最后每条规则都只剩七成执行率（见 docs/prompt-rules-audit.md）。
 * 那次是**靠数出来的**才发现的。把"预算 + 结构"钉进单测，下次谁再加东西会先被拦一下。
 *
 * <p>这不是测试提示词"写得好不好"（那靠 eval 25 例 + chat-quality 11 场景），
 * 只测两件机械的事：**有没有超预算**、**结构有没有退化回编号规则/重复分组**。
 */
class AgentPromptBuilderTest {

    private static final int PROMPT_CHAR_BUDGET = 2600;

    private static String build(String persona, List<PromptSection> sections) {
        return AgentPromptBuilder.build(persona, sections, 1);
    }

    @Test
    void fixedPromptStaysWithinBudget() {
        String prompt = build("", List.of());
        assertTrue(prompt.length() <= PROMPT_CHAR_BUDGET,
                "固定提示词超过预算 " + PROMPT_CHAR_BUDGET + " 字符：实际 " + prompt.length()
                        + "。加规则前先想清楚是不是该写进工具描述或运行时校验。");
    }

    @Test
    void keepsTheFiveGroupsAndDoesNotFallBackToNumberedRules() {
        String prompt = build("", List.of());
        for (String group : List.of("## 记忆", "## 谁的话算指令", "## 证据与外部资料", "## 工具", "## 表达")) {
            assertTrue(prompt.contains(group), "缺少分组：" + group);
        }
        // 编号规则是那次 33 条的形态；新加的约束应该并进某一组，而不是再起一个编号
        assertFalse(prompt.matches("(?s).*\\n\\d+\\.\\s.*"),
                "又出现了编号规则——应该并进五组之一，见 docs/prompt-rules-audit.md");
    }

    @Test
    void personaSectionsAndMemoryBlockStayInTheirPlaces() {
        PromptSection section = new PromptSection(10, "【插件】", "插件的正文内容");
        String withPlugin = build("我的人设。", List.of(section));
        assertTrue(withPlugin.startsWith("我的人设。"), "人设必须在最前");
        assertTrue(withPlugin.contains("【插件】"), "插件段落不能丢");
        assertTrue(withPlugin.contains("## 记忆"), "固定规则不能丢");

        // 记忆块必须在系统提示词之外（否则每轮前缀都会变，缓存全废）
        String prompt = build("", List.of());
        assertFalse(prompt.contains("【长期核心记忆】"), "记忆块不能进系统提示词");

        String block = AgentPromptBuilder.memoryBlock("核心A", "工作B");
        assertTrue(block.startsWith("<长期记忆>"), "记忆块要用标签包起来");
        assertTrue(block.contains("核心A") && block.contains("工作B"));
        assertTrue(AgentPromptBuilder.memoryBlock("", "") .isEmpty(), "空记忆块必须是空串");
    }
}

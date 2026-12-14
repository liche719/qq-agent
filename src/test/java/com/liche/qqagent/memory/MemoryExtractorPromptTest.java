package com.liche.qqagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.liche.qqagent.agent.ContextStore;
import com.liche.qqagent.agent.ContextTurn;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 记忆抽取提示词的不变量（2026-12-15）。
 *
 * <p>提示词曾经靠"踩一个坑加一条"长成过 5000+ 字符的补丁楼（系统提示词那边 33 条规则
 * 已经治理过一次，见 docs/prompt-rules-audit.md）。这里把抽取提示词的**预算**和
 * **输出契约**钉进单测：谁再往里塞东西，先被这条测试拦一下。
 */
class MemoryExtractorPromptTest {

    /** 固定提示词 + 一小段对话的上限；生产上 buildPrompt 的固定部分约 4600 字符 */
    private static final int PROMPT_BUDGET = 6200;

    @Test
    void extractorPromptStaysWithinBudgetAndKeepsOutputContract() {
        ChatModel chatModel = mock(ChatModel.class);
        ContextStore contextStore = mock(ContextStore.class);
        MemoryService memoryService = mock(MemoryService.class);
        when(contextStore.getRecent("u1", 20)).thenReturn(List.of(
                new ContextTurn("user", "周五的嵌入式课在 6f404")));
        when(memoryService.listActive("u1", Memory.KIND_TASK)).thenReturn(List.of());
        when(memoryService.listAlwaysInject("u1")).thenReturn(List.of());
        when(chatModel.chat(anyString())).thenReturn("{}");

        MemoryExtractor extractor = new MemoryExtractor(chatModel, contextStore, memoryService,
                new ObjectMapper(), 20);
        extractor.extract("u1");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(chatModel).chat(prompt.capture());
        String text = prompt.getValue();

        assertTrue(text.length() <= PROMPT_BUDGET,
                "抽取提示词超过预算 " + PROMPT_BUDGET + " 字符：实际 " + text.length()
                        + "。往里加内容前先想清楚：是该写进工具描述/运行时校验，还是真的需要提示词。");
        // 输出契约：少一个字段，提取就会静默丢一类记忆
        for (String key : List.of("coreCandidates", "coreUpdates", "episodes", "newWorkItems",
                "facts", "duplicates", "state", "subject", "predicate", "object", "sourceMessageIds")) {
            assertTrue(text.contains(key), "抽取提示词缺少输出字段约定：" + key);
        }
        assertTrue(text.contains("JSON"), "必须要求只输出 JSON");
    }
}

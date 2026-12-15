package com.liche.qqagent.config;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 思考模式回传（2026-12-15）：DeepSeek 要求多轮/工具轮把上一轮 assistant 的 reasoning_content
 * 原样带回；否则第二轮直接 HTTP 400（群里实测：提前发第一句后 400）。
 */
class OpenAiRequestFactoryTest {

    @Test
    void assistantThinkingIsSerializedAsReasoningContent() {
        AiMessage message = AiMessage.builder()
                .text("好的")
                .thinking("先想想该不该回")
                .build();

        JsonNode json = OpenAiRequestFactory.toOpenAiMessage(message);

        assertEquals("assistant", json.path("role").asText());
        assertEquals("好的", json.path("content").asText());
        assertEquals("先想想该不该回", json.path("reasoning_content").asText());
    }

    @Test
    void toolCallAssistantKeepsReasoningContentAlongsideToolCalls() {
        ToolExecutionRequest call = ToolExecutionRequest.builder()
                .id("call_1").name("sayToUser").arguments("{\"text\":\"hi\"}").build();
        AiMessage message = AiMessage.builder()
                .text("")
                .thinking("要用工具")
                .toolExecutionRequests(List.of(call))
                .build();

        JsonNode json = OpenAiRequestFactory.toOpenAiMessage(message);

        assertEquals("要用工具", json.path("reasoning_content").asText());
        assertEquals("call_1", json.path("tool_calls").path(0).path("id").asText());
        assertEquals("sayToUser", json.path("tool_calls").path(0).path("function").path("name").asText());
    }

    @Test
    void plainAssistantMessageHasNoReasoningContentField() {
        JsonNode json = OpenAiRequestFactory.toOpenAiMessage(AiMessage.from("你好"));
        assertFalse(json.has("reasoning_content"), "没有思考内容的历史 assistant 消息不硬塞空字段");
        assertEquals("你好", json.path("content").asText());
    }

    @Test
    void userMessageIsUnchanged() {
        JsonNode json = OpenAiRequestFactory.toOpenAiMessage(UserMessage.from("在吗"));
        assertEquals("user", json.path("role").asText());
        assertEquals("在吗", json.path("content").asText());
        assertTrue(!json.has("reasoning_content"));
    }
}

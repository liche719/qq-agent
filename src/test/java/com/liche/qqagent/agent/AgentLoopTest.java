package com.liche.qqagent.agent;

import com.liche.qqagent.media.MediaToolContextService;
import com.liche.qqagent.network.PublicUrlValidator;
import com.liche.qqagent.tool.ToolRegistry;
import com.liche.qqagent.tool.ToolStatusService;
import com.liche.qqagent.tool.ToolExecutionOutcome;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLoopTest {

    @Test
    void appendsDistinctChineseToolNamesInInvocationOrder() {
        Set<String> tools = new LinkedHashSet<>();
        tools.add("searchWeb");
        tools.add("saveImportantMedia");
        tools.add("searchWeb");

        assertEquals("已处理。\n\n> _调用工具：搜索、保存文件_",
                ToolReplyFormatting.appendToolFooter("已处理。", tools));
    }

    @Test
    void leavesReplyUnchangedWhenNoToolsWereCalled() {
        assertEquals("普通回复", ToolReplyFormatting.appendToolFooter("普通回复", Set.of()));
    }

    @Test
    void findsTheCompleteToolFooterForFinalStreamFrame() {
        String reply = "回答内容。\n\n> _调用工具：搜索、保存文件_";

        assertEquals("回答内容。".length(), ToolReplyFormatting.toolFooterStart(reply));
    }

    @Test
    void displaysTheDedicatedLatestSearchToolInChinese() {
        Set<String> tools = new LinkedHashSet<>();
        tools.add("searchLatestWeb");

        assertEquals("已处理。\n\n> _调用工具：搜索_",
                ToolReplyFormatting.appendToolFooter("已处理。", tools));
    }

    @Test
    void acceptsConfiguredDisplayNamesForAdditionalDeployments() {
        Set<String> tools = new LinkedHashSet<>();
        tools.add("searchWeb");
        tools.add("customTool");
        Map<String, String> labels = Map.of("searchWeb", "联网检索", "customTool", "自定义动作");

        assertEquals("已处理。\n\n> _调用工具：联网检索、自定义动作_",
                ToolReplyFormatting.appendToolFooter("已处理。", tools, labels));
    }

    @Test
    void appendsFailureReasonAfterAutomaticRetry() {
        Map<String, ToolExecutionOutcome> failures = new LinkedHashMap<>();
        failures.put("readWebPage", ToolExecutionOutcome.failure("网页内容超过安全读取上限", 2));

        String result = ToolReplyFormatting.appendToolFailureNotice("我暂时无法读取该页面。", failures,
                null, true);

        assertEquals("我暂时无法读取该页面。\n\n⚠️ 工具调用未完成：读取网页已自动重试1次仍失败，原因：网页内容超过安全读取上限", result);
    }

    @Test
    void distinguishesPartialAndUnknownToolResults() {
        Map<String, ToolExecutionOutcome> failures = new LinkedHashMap<>();
        failures.put("sendDownloadedFile", ToolExecutionOutcome.partial("文件已下载但发送失败", 1));
        failures.put("downloadWebFile", ToolExecutionOutcome.unknown("请求超时，无法确认是否已保存", 1));

        String result = ToolReplyFormatting.appendToolFailureNotice("正在处理。", failures, null, true);

        assertTrue(result.contains("发送文件部分完成"));
        assertTrue(result.contains("下载文件结果无法确认"));
    }

    @Test
    void removesTrailingModelGeneratedToolDisclosureWhenProgramHasToolResults() {
        Set<String> tools = new LinkedHashSet<>();
        tools.add("searchWeb");
        String reply = "我找到了官方公告。\n\n**工具调用说明**\n- 调用了搜索工具\n- 已读取结果";

        assertEquals("我找到了官方公告。", ToolReplyFormatting.stripModelToolDisclosure(reply));
    }

    @Test
    void removesModelGeneratedToolDisclosureEvenWhenNoToolActuallySucceeded() {
        String reply = "工具调用说明：这是一段概念介绍。";

        assertEquals("", ToolReplyFormatting.stripModelToolDisclosure(reply));
    }

    @Test
    void removesMarkdownToolFooterGeneratedByTheModel() {
        String reply = "我先看看。\n\n> _调用工具：查询提醒_";

        assertEquals("我先看看。", ToolReplyFormatting.stripModelToolDisclosure(reply));
    }

    @Test
    void acceptsOnlyBoundedSupportedImageDataUrls() {
        AgentLoop loop = new AgentLoop(Mockito.mock(StreamingChatModel.class), Mockito.mock(ToolRegistry.class),
                Mockito.mock(ToolStatusService.class), Mockito.mock(MediaToolContextService.class),
                new PublicUrlValidator(), 4);

        assertEquals("data:image/png;base64,AA==", loop.downloadImageAsDataUrl("data:image/png;base64,AA=="));
        assertNull(loop.downloadImageAsDataUrl("data:text/html;base64,PGgxPk5vPC9oMT4="));
        assertNull(loop.downloadImageAsDataUrl("data:image/png;base64,MTIzNDU="));
    }

    @Test
    void firstSentenceIsNotEarlyFlushedWhenItIsTheWholeReply() {
        // 2026-12-16 线上：55 字整条回复恰好以句号收尾 → 被提前整条发出 → 剩余为空被当"没说话"再叫一轮模型
        // → 第二轮 assistant 没 reasoning_content 撞 HTTP 400，用户多收到一条续写 + 一句报错。
        String whole = "姐姐这个说得细，我查到的只是剧透没实锤，那这句话就听姐姐的，哥伦比娅管月亮不管生死。";
        assertTrue(whole.length() >= 40, "用例本身要够长才会走到提前发判定");
        assertEquals(-1, AgentLoop.firstFlushableBoundary(whole), "整条回复只有这一句（句号在末尾）时不该提前发");

        String withMore = whole + "我先去把剧情看完，回头再跟你细说。";
        assertEquals(whole.length(), AgentLoop.firstFlushableBoundary(withMore), "后面还有实质内容时才提前发第一句");
    }

    @Test
    void firstSentenceBoundaryRequiresRealContentAfterIt() {
        String sentence = "姐姐这个说得细，我查到的只是剧透没实锤，那这句话就听姐姐的，哥伦比娅管月亮不管生死。";
        assertTrue(sentence.length() >= 40, "用例本身要够长才会走到提前发判定");
        assertEquals(-1, AgentLoop.firstFlushableBoundary(sentence + "   "), "边界后只有空白也不算有下文");
        assertEquals(sentence.length(), AgentLoop.firstFlushableBoundary(sentence + "那"),
                "边界后哪怕只到一个字，也说明后面还有话");
        assertEquals(-1, AgentLoop.firstFlushableBoundary("[不回] 姐姐这个说得细，我查到的只是剧透，没实锤。后面还有"),
                "带 [不回] 前缀的不能提前发半截");
        assertEquals(-1, AgentLoop.firstFlushableBoundary("短句。"), "太短不拆");
        assertEquals(-1, AgentLoop.firstFlushableBoundary("第一句里面带 ||| 分隔符，所以不能提前发出去。后面还有内容呢，再补几个字凑够长度吧。"),
                "带 ||| 不能提前发");
    }
}

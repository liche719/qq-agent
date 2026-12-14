package com.liche.qqagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回复拆气泡（2026-12-15 补的单测）。
 *
 * <p>三条硬约束（来自类注释，用户可见、拆错就翻车）：
 * ① 不能超过本轮剩余被动回复额度；② 代码块/表格不拆；③ 太短的碎片别单独成一个气泡。
 */
class ReplySplitterTest {

    private static ReplySplitter splitter(boolean enabled, int maxBubbles, int maxChars,
                                          int threshold, int minChars) {
        return new ReplySplitter(enabled, false, maxBubbles, maxChars, threshold, minChars, 0, 0);
    }

    private static ReplySplitter defaults() {
        return splitter(true, 4, 70, 60, 4);
    }

    @Test
    void sanitizeRemovesMarkersAndEdgeWhitespace() {
        assertEquals("第一句\n第二句", ReplySplitter.sanitize("  第一句|||第二句  "));
        assertEquals("A\n\nB", ReplySplitter.sanitize("A\n\n\n\nB"));
        assertEquals("", ReplySplitter.sanitize(null));
    }

    @Test
    void shortReplyStaysSingleBubble() {
        List<String> parts = defaults().split("在呢，怎么了？", 4);
        assertEquals(List.of("在呢，怎么了？"), parts);
    }

    @Test
    void explicitMarkersAreRespectedAndBlankPiecesDropped() {
        List<String> parts = defaults().split("第一句。|||第二句。|||第三句。", 4);
        assertEquals(List.of("第一句。", "第二句。", "第三句。"), parts);
        // 连续 ||| 产生的空段要被丢掉（注意别让整行以 | 开头/结尾——那会被当成表格行）
        assertEquals(List.of("一", "二"), defaults().split("一||||||二", 4));
    }

    @Test
    void budgetCapsBubbleCountByMergingTail() {
        List<String> parts = defaults().split("一。|||二。|||三。|||四。", 2);
        assertEquals(2, parts.size());
        assertEquals("一。", parts.get(0));
        assertEquals("二。三。四。", parts.get(1));
    }

    @Test
    void budgetOneDegradesToSanitizedSingleMessage() {
        List<String> parts = defaults().split("第一句。|||第二句。", 1);
        assertEquals(List.of("第一句。\n第二句。"), parts);
    }

    @Test
    void codeFenceIsNotSplit() {
        String text = "看这段：\n```java\nint a = 1;\n```\n就这。";
        assertEquals(List.of(text), defaults().split(text, 4));
    }

    @Test
    void tableIsNotSplit() {
        String text = "| 列1 | 列2 |\n| --- | --- |\n| a | b |";
        assertEquals(List.of(text), defaults().split(text, 4));
    }

    @Test
    void longTextSplitsWithoutExceedingSingleBubbleLimit() {
        String longSentence = "这是一句用来测试分气泡的长度足够长的句子，它里面有一个逗号，还有更多更多的字来撑长度。";
        String text = String.join("\n\n", longSentence, longSentence, longSentence);
        List<String> parts = defaults().split(text, 4);
        assertTrue(parts.size() > 1, "长回复应该拆成多个气泡");
        assertTrue(parts.size() <= 4, "不能超过 maxBubbles");
        for (String part : parts) {
            assertTrue(part.length() <= 70, "单个气泡不能超过 70 字：" + part.length());
        }
    }

    @Test
    void toolFooterStaysWithTheLastBubble() {
        String text = "第一句。|||第二句。\n\n> _调用工具：搜索_";
        List<String> parts = defaults().split(text, 4);
        assertEquals(2, parts.size());
        assertTrue(parts.get(1).endsWith("> _调用工具：搜索_"), "尾注必须跟着最后一条");
        assertFalse(parts.get(0).contains("调用工具"));
    }

    @Test
    void disabledSplitterStillSanitizesMarkers() {
        ReplySplitter disabled = splitter(false, 4, 70, 60, 4);
        assertEquals(List.of("甲\n乙"), disabled.split("甲|||乙", 4));
        assertFalse(disabled.active());
    }

    @Test
    void budgetZeroTreatedAsOne() {
        assertEquals(1, defaults().split("甲。|||乙。", 0).size());
    }
}

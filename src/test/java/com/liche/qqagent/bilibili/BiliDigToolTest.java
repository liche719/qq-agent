package com.liche.qqagent.bilibili;

import com.liche.qqagent.search.DeepSeekSearchClient;
import com.liche.qqagent.search.SearxngClient;
import com.liche.qqagent.tool.ToolBusinessResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定向找 B 站视频：只保留视频页、限制条数、摘要截断、搜索失败/空结果的文案。
 */
class BiliDigToolTest {

    private static SearxngClient.SearchHit hit(String url, String title, String content) {
        return new SearxngClient.SearchHit(url, title, content, "2026-12-01");
    }

    private static DeepSeekSearchClient searchClient(List<SearxngClient.SearchHit> hits) {
        DeepSeekSearchClient deepSeek = mock(DeepSeekSearchClient.class);
        when(deepSeek.enabled()).thenReturn(true);
        when(deepSeek.searchWithOutcome(anyString(), any()))
                .thenReturn(new DeepSeekSearchClient.SearchOutcome(hits, false, ""));
        return deepSeek;
    }

    @Test
    void keepsOnlyBilibiliVideoPagesAndCapsAtSix() {
        List<SearxngClient.SearchHit> hits = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            hits.add(hit("https://www.bilibili.com/video/BV1video" + i, "视频" + i, "摘要" + i));
        }
        hits.add(hit("https://www.bilibili.com/read/cv123", "专栏文章", "不该出现"));
        hits.add(hit("https://b23.tv/short", "短链", "不该出现"));
        hits.add(hit(null, "无链接", "不该出现"));

        ToolBusinessResult result = new BiliDigTool(searchClient(hits)).digBilibili("AI", null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("6 条"), result.content());
        assertTrue(result.content().contains("视频1"), result.content());
        assertTrue(result.content().contains("视频6"), result.content());
        assertFalse(result.content().contains("视频7"), result.content());
        assertFalse(result.content().contains("专栏文章"), result.content());
        assertFalse(result.content().contains("短链"), result.content());
        assertFalse(result.content().contains("无链接"), result.content());
    }

    @Test
    void truncatesLongSummaryAndToleratesNullTitleAndContent() {
        String longSummary = "摘".repeat(130);
        List<SearxngClient.SearchHit> hits = List.of(
                hit("https://www.bilibili.com/video/BV1aa", null, null),
                hit("https://www.bilibili.com/video/BV1bb", "  标题\n换行  ", longSummary));

        ToolBusinessResult result = new BiliDigTool(searchClient(hits)).digBilibili("AI", null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("标题 换行"), result.content());
        assertTrue(result.content().contains("摘".repeat(119) + "…"), result.content());
        assertFalse(result.content().contains("摘".repeat(121)), result.content());
    }

    @Test
    void passesSiteFilterAndDaysToSearch() {
        DeepSeekSearchClient deepSeek = searchClient(List.of(
                hit("https://www.bilibili.com/video/BV1aa", "视频", "摘要")));
        new BiliDigTool(deepSeek).digBilibili("  AI 记忆  ", 7);

        ArgumentCaptor<LocalDate> after = ArgumentCaptor.forClass(LocalDate.class);
        verify(deepSeek).searchWithOutcome(eq("AI 记忆 site:bilibili.com"), after.capture());
        assertEquals(LocalDate.now().minusDays(7), after.getValue());
    }

    @Test
    void nonPositiveDaysMeansNoDateFilter() {
        DeepSeekSearchClient deepSeek = searchClient(List.of(
                hit("https://www.bilibili.com/video/BV1aa", "视频", "摘要")));
        new BiliDigTool(deepSeek).digBilibili("AI", 0);
        verify(deepSeek).searchWithOutcome(eq("AI site:bilibili.com"), isNull());
    }

    @Test
    void noVideoHitsReportsFailureWithKeyword() {
        DeepSeekSearchClient deepSeek = searchClient(List.of(
                hit("https://www.bilibili.com/read/cv1", "专栏", "x")));
        ToolBusinessResult result = new BiliDigTool(deepSeek).digBilibili("冷门关键词", null);
        assertFalse(result.successful(), result.content());
        assertTrue(result.content().contains("冷门关键词"), result.content());
        assertTrue(result.content().contains("没找到"), result.content());
    }

    @Test
    void blankQueryAndDisabledSearchFailBeforeCallingSearch() {
        DeepSeekSearchClient deepSeek = searchClient(List.of());
        BiliDigTool tool = new BiliDigTool(deepSeek);

        assertTrue(tool.digBilibili("  ", null).content().contains("没给关键词"));
        verify(deepSeek, never()).searchWithOutcome(anyString(), any());

        when(deepSeek.enabled()).thenReturn(false);
        assertTrue(tool.digBilibili("AI", null).content().contains("没有能用的网页搜索"));
        verify(deepSeek, never()).searchWithOutcome(anyString(), any());
    }

    @Test
    void searchFailureIsReportedNotAsNoMatch() {
        DeepSeekSearchClient deepSeek = mock(DeepSeekSearchClient.class);
        when(deepSeek.enabled()).thenReturn(true);
        when(deepSeek.searchWithOutcome(anyString(), any()))
                .thenReturn(new DeepSeekSearchClient.SearchOutcome(List.of(), true, "HTTP 503"));

        ToolBusinessResult result = new BiliDigTool(deepSeek).digBilibili("AI", null);

        assertFalse(result.successful(), result.content());
        assertTrue(result.content().contains("搜索接口出错"), result.content());
        assertTrue(result.content().contains("HTTP 503"), result.content());
        assertFalse(result.content().contains("没找到 B 站的视频"), result.content());
    }
}

package com.liche.qqagent.search;

import com.liche.qqagent.tool.ToolStatusService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SearchToolTest {

    @Test
    void searchWithoutCountUsesTheDefaultOfSix() {
        SearxngClient client = mock(SearxngClient.class);
        // 第二个参数是 timeoutSeconds（不是条数）：SearXNG 兜底路径传的是超时
        when(client.search("query", 10, null)).thenReturn(hits(12));
        SearchTool tool = new SearchTool(client, mock(WebPageTool.class), mock(ToolStatusService.class), 10, 10, 0, 1200, "Asia/Shanghai");

        String result = tool.searchWeb("query");

        // 2026-10-27 起工具描述与实现都把"不指定条数"的默认值改成 6（原来 10），
        // 所以传 12 条命中只应渲染 6 条
        assertEquals(6, result.lines().filter(line -> line.matches("\\d+\\. .*" )).count());
    }

    @Test
    void verifiedSearchClearlySeparatesCandidatesFromVerifiedFacts() {
        SearxngClient client = mock(SearxngClient.class);
        // searchVerifiedWeb 会把「当前年月」拼进查询（每年每月都变），所以按前缀匹配而不是写死月份
        when(client.search(org.mockito.ArgumentMatchers.startsWith("policy "), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.eq("year"))).thenReturn(hits(3));
        SearchTool tool = new SearchTool(client, mock(WebPageTool.class), mock(ToolStatusService.class), 10, 10, 0, 1200, "Asia/Shanghai");

        String result = tool.searchVerifiedWeb("policy");

        assertTrue(result.contains("当前仅得到搜索候选和摘要，不代表事实已核实"));
        assertTrue(result.contains("独立发布者域名数"));
    }

    private List<SearxngClient.SearchHit> hits(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(index -> new SearxngClient.SearchHit(
                        "https://source" + index + ".example/article-" + index,
                        "Title " + index, "Summary " + index, "2026-09-01"))
                .toList();
    }

    @Test
    void deepSeekFailureIsNotReportedAsNoResults() {
        SearxngClient searxng = mock(SearxngClient.class);
        when(searxng.search(anyString(), anyInt(), any())).thenReturn(List.of());
        DeepSeekSearchClient deepSeek = mock(DeepSeekSearchClient.class);
        when(deepSeek.enabled()).thenReturn(true);
        when(deepSeek.searchWithOutcome(anyString(), any(), anyInt()))
                .thenReturn(new DeepSeekSearchClient.SearchOutcome(List.of(), true, "HTTP 503"));
        ToolStatusService status = mock(ToolStatusService.class);
        when(status.currentUserId()).thenReturn("u1");
        SearchTool tool = new SearchTool(searxng, deepSeek, mock(WebPageTool.class), status,
                10, 10, 0, 1200, "Asia/Shanghai");

        String result = tool.searchWeb("query", null);

        assertTrue(result.contains("DS 搜索失败了"), result);
        assertTrue(result.contains("HTTP 503"), result);
    }
}

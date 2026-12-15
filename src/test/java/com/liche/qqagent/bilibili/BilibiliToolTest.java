package com.liche.qqagent.bilibili;

import com.liche.qqagent.tool.ToolBusinessResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 读视频工具（字幕 / 视频模型 / 抽帧的编排与降级）的离线单测。
 *
 * <p>视频理解与抽帧服务传 null：这里只验证编排层——字幕失败能不能降级、分P选择、
 * 以及"只依据简介"的提示有没有对应的简介内容。
 */
class BilibiliToolTest {

    private static final String BVID = "BV1xx411c7mD";
    private static final int MAX_TRANSCRIPT_CHARS = 6000;

    private BilibiliClient client;
    private BiliViewLogRepository viewLogs;
    private BilibiliTool tool;

    @BeforeEach
    void setUp() {
        client = mock(BilibiliClient.class);
        viewLogs = mock(BiliViewLogRepository.class);
        tool = new BilibiliTool(client, null, null, false, null,
                MAX_TRANSCRIPT_CHARS, 62_914_560L, viewLogs);
    }

    @Test
    void transcriptFailureDegradesInsteadOfFailingWholeRead() throws Exception {
        stubVideo(info("测试视频", "这是简介内容", List.of(new BilibiliClient.Page(1, 456L, "P1", 100))));
        when(client.transcript(BVID, 456L, MAX_TRANSCRIPT_CHARS))
                .thenThrow(new IOException("B 站接口 HTTP 503"));

        ToolBusinessResult result = tool.readBilibiliVideo(BVID);

        assertTrue(result.successful(), "字幕接口抽风不该把整条视频判死：" + result.content());
        assertTrue(result.content().contains("字幕：取字幕失败"), result.content());
        assertTrue(result.content().contains("HTTP 503"), result.content());
        assertTrue(result.content().contains("简介：这是简介内容"), result.content());
        assertTrue(result.content().contains("只能"), result.content());
        verify(viewLogs).save(any(BiliViewLog.class));
    }

    @Test
    void missingPagesStillIncludesDescription() throws Exception {
        stubVideo(info("测试视频", "这是简介内容", List.of()));

        ToolBusinessResult result = tool.readBilibiliVideo(BVID);

        assertTrue(result.successful(), result.content());
        // 失败分支的文案让模型"只能依据上面的简介"，那简介就必须真的在工具结果里
        assertTrue(result.content().contains("简介：这是简介内容"), result.content());
        assertTrue(result.content().contains("拿不到分P信息"), result.content());
        assertTrue(result.content().contains("只看到了标题和简介"), result.content());
        verify(client, never()).transcript(anyString(), anyLong(), anyInt());
    }

    @Test
    void availableTranscriptIsAppendedAndRecorded() throws Exception {
        stubVideo(info("测试视频", "简介", List.of(new BilibiliClient.Page(1, 456L, "P1", 100))));
        when(client.transcript(BVID, 456L, MAX_TRANSCRIPT_CHARS))
                .thenReturn(new BilibiliClient.Transcript(true, "", "zh-CN", false, "[00:01] 大家好"));

        ToolBusinessResult result = tool.readBilibiliVideo(BVID);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("字幕（zh-CN，UP主上传）"), result.content());
        assertTrue(result.content().contains("[00:01] 大家好"), result.content());
        assertFalse(result.content().contains("只能"), result.content());

        ArgumentCaptor<BiliViewLog> captor = ArgumentCaptor.forClass(BiliViewLog.class);
        verify(viewLogs).save(captor.capture());
        assertEquals(BiliViewLog.OUTCOME_TRANSCRIPT, captor.getValue().getOutcome());
        assertTrue(captor.getValue().getDetail().contains("字"), captor.getValue().getDetail());
    }

    @Test
    void selectedPageComesFromPageParameter() throws Exception {
        stubVideo(info("多P视频", "", List.of(
                new BilibiliClient.Page(1, 111L, "第一P", 60),
                new BilibiliClient.Page(2, 222L, "第二P", 70),
                new BilibiliClient.Page(3, 333L, "第三P", 80))));
        when(client.parse(BVID)).thenReturn(new BilibiliClient.VideoRef(BVID, null, 2));
        when(client.transcript(anyString(), anyLong(), anyInt()))
                .thenReturn(new BilibiliClient.Transcript(false, "这个视频没有可用字幕。", "", false, ""));

        ToolBusinessResult result = tool.readBilibiliVideo(BVID);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("分P：第 2/3 P（第二P）"), result.content());
        verify(client).transcript(BVID, 222L, MAX_TRANSCRIPT_CHARS);
    }

    @Test
    void titleMatchIsMarkedAsVerifiedByTitle() throws Exception {
        String title = "他转发过来的标题";
        when(client.parse(title)).thenThrow(new BilibiliClient.BilibiliException("认不出这是哪个视频"));
        when(client.searchByTitle(title)).thenReturn(BVID);
        stubVideo(info("转发的视频", "简介", List.of(new BilibiliClient.Page(1, 456L, "P1", 100))));
        when(client.transcript(BVID, 456L, MAX_TRANSCRIPT_CHARS))
                .thenReturn(new BilibiliClient.Transcript(false, "这个视频没有可用字幕。", "", false, ""));

        ToolBusinessResult result = tool.readBilibiliVideo(title);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("按他转发过来的标题搜到的"), result.content());
        assertTrue(result.content().contains(title), result.content());
        assertTrue(result.content().contains("字幕：这个视频没有可用字幕"), result.content());
        assertTrue(result.content().contains("只能"), result.content());
    }

    @Test
    void searchApiFailureIsReportedHonestlyInsteadOfAsNoMatch() throws Exception {
        String title = "他转发过来的标题";
        when(client.parse(title)).thenThrow(new BilibiliClient.BilibiliException("认不出这是哪个视频"));
        when(client.searchByTitle(title)).thenThrow(new BilibiliClient.BilibiliException(
                "按标题去 B 站搜失败（-412：请求过于频繁），这次没法确认是哪条视频，让他把链接或 BV 号发来。"));

        ToolBusinessResult result = tool.readBilibiliVideo(title);

        assertFalse(result.successful(), result.content());
        assertTrue(result.content().contains("搜失败"), result.content());
        assertTrue(result.content().contains("-412"), result.content());
        assertFalse(result.content().contains("也没有标题完全一致的视频"), result.content());
    }

    @Test
    void unmatchedTitleAsksForLinkWithoutGuessing() throws Exception {
        String title = "他转发过来的标题";
        when(client.parse(title)).thenThrow(new BilibiliClient.BilibiliException("认不出这是哪个视频"));
        when(client.searchByTitle(title)).thenReturn(null);

        ToolBusinessResult result = tool.readBilibiliVideo(title);

        assertFalse(result.successful(), result.content());
        assertTrue(result.content().contains("没有"), result.content());
        assertTrue(result.content().contains("链接或 BV 号"), result.content());
    }

    private void stubVideo(BilibiliClient.VideoInfo info) throws Exception {
        when(client.parse(BVID)).thenReturn(new BilibiliClient.VideoRef(BVID, null, null));
        when(client.videoInfo(any())).thenReturn(info);
    }

    private static BilibiliClient.VideoInfo info(String title, String desc, List<BilibiliClient.Page> pages) {
        return new BilibiliClient.VideoInfo(BVID, 42L, title, desc, "UP主", 100, pages);
    }

    @Test
    void outOfRangePageIsReportedAndFallsBackToFirstPage() throws Exception {
        BilibiliClient.VideoInfo info = new BilibiliClient.VideoInfo(BVID, 42L, "标题", "", "UP", 100,
                List.of(new BilibiliClient.Page(1, 456L, "P1", 100),
                        new BilibiliClient.Page(2, 457L, "P2", 120)));
        when(client.parse(BVID)).thenReturn(new BilibiliClient.VideoRef(BVID, 42L, 99));
        when(client.videoInfo(any())).thenReturn(info);
        when(client.transcript(BVID, 456L, MAX_TRANSCRIPT_CHARS))
                .thenReturn(new BilibiliClient.Transcript(true, "", "zh-CN", false, "字幕内容"));

        ToolBusinessResult result = tool.readBilibiliVideo(BVID);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("第 99 P 不存在"), result.content());
        assertTrue(result.content().contains("读的是第 1 P"), result.content());
        verify(client).transcript(BVID, 456L, MAX_TRANSCRIPT_CHARS);
    }
}

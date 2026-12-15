package com.liche.qqagent.bilibili;

import com.liche.qqagent.tool.ToolBusinessResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「看有没有人回复我发过的评论」的过滤/去重/失败上报。
 *
 * <p>这里锁三个真实问题：
 * <ul>
 *   <li>楼中楼回复的台账存的是 root_rpid；查回复要用根评论 id，拿自己那条回复的 rpid 当 root 会漏掉别人回它的回复；</li>
 *   <li>javadoc 写着过滤"自己发的（同 mid）"，旧实现只按 rpid 去重，自己回自己的也会被当成新回复；</li>
 *   <li>全量拉取失败时旧实现说"还没有人回复你"——而 {@code BilibiliClient.replies} 特意抛异常就是为了避免这种误报。</li>
 * </ul>
 */
class BiliCommentToolRepliesTest {

    private static final String MY_MID = "999";

    private BilibiliClient client;
    private BiliCommentLogRepository comments;
    private BiliCommentTool tool;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(BilibiliClient.class);
        comments = mock(BiliCommentLogRepository.class);
        when(client.configured()).thenReturn(true);
        when(client.myMid()).thenReturn(MY_MID);
        tool = new BiliCommentTool(client, null, comments,
                (dev.langchain4j.model.chat.ChatModel) null,
                (com.liche.qqagent.media.ImageGenClient) null);
    }

    @Test
    void listsRepliesToTopLevelComment() throws Exception {
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(100L, 0L, 1L, "BV1top000001", "顶层视频")));
        when(client.replies(1L, 100L, 10)).thenReturn(List.of(
                reply(200L, 100L, 555L, "甲", "说得对")));

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("有 1 条新回复"), result.content());
        assertTrue(result.content().contains("甲"), result.content());
        assertTrue(result.content().contains("你的评论 rpid=100"), result.content());
        assertTrue(result.content().contains("对方回复 rpid=200"), result.content());
    }

    @Test
    void replyLogQueriesRootCommentAndOnlyShowsRepliesToThatReply() throws Exception {
        // 它自己在 100 楼下回了一条 rpid=300；台账 root_rpid=100、rpid=300
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(300L, 100L, 1L, "BV1top000001", "顶层视频")));
        when(client.replies(1L, 100L, 10)).thenReturn(List.of(
                reply(400L, 300L, 555L, "甲", "回你的回复"),
                reply(401L, 100L, 556L, "乙", "回根评论")));

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("甲"), result.content());
        assertTrue(result.content().contains("对方回复 rpid=400"), result.content());
        assertFalse(result.content().contains("乙"), "楼中楼台账只该看回它那条回复的人：" + result.content());
        verify(client).replies(1L, 100L, 10);
        verify(client, never()).replies(1L, 300L, 10);
    }

    @Test
    void selfRepliesAreFilteredByMid() throws Exception {
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(100L, 0L, 1L, "BV1top000001", "顶层视频")));
        when(client.replies(1L, 100L, 10)).thenReturn(List.of(
                reply(200L, 100L, Long.parseLong(MY_MID), "我自己", "自己回自己"),
                reply(201L, 100L, 555L, "甲", "别人回")));

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertFalse(result.content().contains("我自己"), result.content());
        assertTrue(result.content().contains("甲"), result.content());
        assertTrue(result.content().contains("有 1 条新回复"), result.content());
    }

    @Test
    void alreadyRepliedRepliesAreSkipped() throws Exception {
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(100L, 0L, 1L, "BV1top000001", "顶层视频")));
        when(client.replies(1L, 100L, 10)).thenReturn(List.of(
                reply(200L, 100L, 555L, "甲", "回过啦")));
        when(comments.existsByParentRpidAndResultCode(200L, 0)).thenReturn(true);

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("还没有人回复你"), result.content());
    }

    @Test
    void dedupesSameReplyFromTopLevelAndReplyLogs() throws Exception {
        // 新→旧：先楼中楼回复（300），再顶层评论（100）；两者 root 都是 100
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(300L, 100L, 1L, "BV1top000001", "顶层视频"),
                        log(100L, 0L, 1L, "BV1top000001", "顶层视频")));
        when(client.replies(1L, 100L, 10)).thenReturn(List.of(
                reply(400L, 300L, 555L, "甲", "回它的回复"),
                reply(401L, 100L, 556L, "乙", "回根评论")));

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("有 2 条新回复"), result.content());
        assertEquals(1, occurrences(result.content(), "rpid=400"), "同一条回复不能重复列：" + result.content());
        assertEquals(1, occurrences(result.content(), "rpid=401"), result.content());
        verify(client, times(2)).replies(1L, 100L, 10);
    }

    @Test
    void allFetchFailuresAreReportedAsFailureNotAsNoReplies() throws Exception {
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(100L, 0L, 1L, "BV1top000001", "视频A"),
                        log(101L, 0L, 2L, "BV1top000002", "视频B")));
        when(client.replies(eq(1L), eq(100L), anyInt()))
                .thenThrow(new BilibiliClient.BilibiliException("拉回复失败（code -352）：风控"));
        when(client.replies(eq(2L), eq(101L), anyInt()))
                .thenThrow(new BilibiliClient.BilibiliException("拉回复失败（code -352）：风控"));

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertFalse(result.successful(), "全失败不能算成功：" + result.content());
        assertTrue(result.content().contains("拉回复失败了"), result.content());
        assertTrue(result.content().contains("-352"), result.content());
        assertTrue(result.content().contains("不是没人回复"), result.content());
        assertFalse(result.content().contains("还没有人回复你"), result.content());
    }

    @Test
    void partialFetchFailureIsMentionedWithoutHidingSuccess() throws Exception {
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L))
                .thenReturn(List.of(log(100L, 0L, 1L, "BV1top000001", "视频A"),
                        log(101L, 0L, 2L, "BV1top000002", "视频B")));
        when(client.replies(eq(1L), eq(100L), anyInt()))
                .thenThrow(new BilibiliClient.BilibiliException("拉回复失败（code -352）：风控"));
        when(client.replies(eq(2L), eq(101L), anyInt())).thenReturn(List.of());

        ToolBusinessResult result = tool.listMyCommentReplies(null);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("1 条评论的回复没拉到"), result.content());
        assertTrue(result.content().contains("-352"), result.content());
        assertFalse(result.content().contains("还没有人回复你"), result.content());
    }

    @Test
    void unconfiguredOrNoCommentHistoryIsHandled() throws Exception {
        when(client.configured()).thenReturn(false);
        assertTrue(tool.listMyCommentReplies(null).content().contains("登录态没配"));

        when(client.configured()).thenReturn(true);
        when(comments.findTop20ByResultCodeAndRpidGreaterThanOrderByIdDesc(0, 0L)).thenReturn(List.of());
        assertTrue(tool.listMyCommentReplies(null).content().contains("还没在 B 站发过评论"));
    }

    private static BiliCommentLog log(long rpid, long rootRpid, long aid, String bvid, String title) {
        BiliCommentLog entry = new BiliCommentLog();
        entry.setRpid(rpid);
        entry.setRootRpid(rootRpid);
        entry.setAid(aid);
        entry.setBvid(bvid);
        entry.setVideoTitle(title);
        entry.setResultCode(0);
        return entry;
    }

    private static BilibiliClient.CommentReply reply(long rpid, long parentRpid, long mid,
                                                     String uname, String message) {
        return new BilibiliClient.CommentReply(rpid, 100L, parentRpid, mid, uname, message, 0L);
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }

    @Test
    void successfulSendIsNotReportedAsFailureWhenLedgerBreaks() throws Exception {
        BilibiliClient localClient = mock(BilibiliClient.class);
        BiliCommentGuard guard = mock(BiliCommentGuard.class);
        BiliCommentLogRepository localComments = mock(BiliCommentLogRepository.class);
        when(localClient.configured()).thenReturn(true);
        when(localClient.videoInfo(any())).thenReturn(
                new BilibiliClient.VideoInfo("BV1top000001", 42L, "标题", "", "UP", 100, List.of()));
        when(guard.reject(anyString(), anyString(), any())).thenReturn(java.util.Optional.empty());
        when(localClient.comment(42L, "好评", null, null))
                .thenReturn(new BilibiliClient.CommentResult(0, "ok", 123L));
        when(localClient.myDisplayName()).thenReturn("笨鱼");
        // 评论已经发出去了，但记账/计数炸了
        org.mockito.Mockito.doThrow(new RuntimeException("ledger down")).when(guard)
                .record(anyString(), anyLong(), anyString(), anyString(), any(), any(), any());
        when(guard.todayCount()).thenThrow(new RuntimeException("db down"));
        BiliCommentTool localTool = new BiliCommentTool(localClient, guard, localComments,
                (dev.langchain4j.model.chat.ChatModel) null,
                (com.liche.qqagent.media.ImageGenClient) null);

        ToolBusinessResult result = localTool.commentBilibili("BV1top000001", "好评", null, null, null);

        assertTrue(result.successful(), "发都发出去了，记账炸了不能报成失败：" + result.content());
        assertTrue(result.content().contains("已经发出去了"), result.content());
        assertTrue(result.content().contains("rpid=123"), result.content());
    }
}

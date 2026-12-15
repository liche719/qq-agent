package com.liche.qqagent.bilibili;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 评论护栏（内容校验、每日上限、同视频一次、冷却间隔、台账落库）的离线单测。
 *
 * <p>护栏是"发评论"这种写操作唯一的硬闸，不靠模型自觉，所以每条拒绝理由都要能被稳定复现。
 */
class BiliCommentGuardTest {

    private static final String BVID = "BV1xx411c7mD";

    private static BiliCommentLogRepository repo() {
        BiliCommentLogRepository repo = mock(BiliCommentLogRepository.class);
        when(repo.countSucceededSince(any())).thenReturn(0L);
        when(repo.countSucceededForVideo(anyString())).thenReturn(0L);
        when(repo.lastSucceededAt()).thenReturn(Optional.empty());
        return repo;
    }

    private static BiliCommentGuard guard(BiliCommentLogRepository repo) {
        return new BiliCommentGuard(repo, true, 5, 10, 200);
    }

    @Test
    void normalShortCommentPasses() {
        assertTrue(guard(repo()).reject(BVID, "这个镜头切得真妙").isEmpty());
    }

    @Test
    void rejectsBlankComment() {
        BiliCommentGuard guard = guard(repo());
        assertTrue(guard.reject(BVID, null).orElseThrow().contains("空的"));
        assertTrue(guard.reject(BVID, "   ").orElseThrow().contains("空的"));
    }

    @Test
    void enforcesMaxCharsBoundary() {
        BiliCommentGuard guard = new BiliCommentGuard(repo(), true, 5, 10, 20);
        assertTrue(guard.reject(BVID, "啊".repeat(20)).isEmpty());
        String rejected = guard.reject(BVID, "啊".repeat(21)).orElseThrow();
        assertTrue(rejected.contains("太长"), rejected);
        assertTrue(rejected.contains("上限 20"), rejected);
    }

    @Test
    void rejectsLinksCaseInsensitivelyAndBareShortLinks() {
        BiliCommentGuard guard = guard(repo());
        for (String text : new String[]{
                "看 http://example.com", "看 https://example.com", "看 HTTPS://EXAMPLE.COM",
                "看 Http://example.com", "www.example.com 这个", "b23.tv/abc123"}) {
            String rejected = guard.reject(BVID, text).orElse(null);
            assertNotNull(rejected, "应该拦下链接：" + text);
            assertTrue(rejected.contains("不放链接"), rejected);
        }
    }

    @Test
    void rejectsCredentialsAndMachinePaths() {
        BiliCommentGuard guard = guard(repo());
        for (String text : new String[]{
                "SESSDATA 在这里", "bili_jct=abc", "密码是啥", "C:\\Users\\me\\a.txt",
                "/opt/qq-agent/.env", "/root/x"}) {
            String rejected = guard.reject(BVID, text).orElse(null);
            assertNotNull(rejected, "应该拦下敏感内容：" + text);
            assertTrue(rejected.contains("不该公开"), rejected);
        }
    }

    @Test
    void sameVideoOnlyBlocksTopLevelComments() {
        BiliCommentLogRepository repo = repo();
        when(repo.countSucceededForVideo(BVID)).thenReturn(1L);
        BiliCommentGuard guard = guard(repo);

        String rejected = guard.reject(BVID, "再来一条").orElseThrow();
        assertTrue(rejected.contains("同一个视频只评一次"), rejected);
        // 楼中楼回复不受"同视频一条"限制，否则别人回它也没法接话
        assertTrue(guard.reject(BVID, "接一句", 100L).isEmpty());
    }

    @Test
    void dailyLimitCountsSucceededComments() {
        BiliCommentLogRepository repo = repo();
        when(repo.countSucceededSince(any())).thenReturn(5L);
        String rejected = guard(repo).reject(BVID, "今天第五条之后").orElseThrow();
        assertTrue(rejected.contains("到上限"), rejected);
        assertTrue(rejected.contains("5 条/天"), rejected);
    }

    @Test
    void cooldownRejectsTooSoonAndAllowsAfterInterval() {
        BiliCommentLogRepository repo = repo();
        when(repo.lastSucceededAt()).thenReturn(Optional.of(LocalDateTime.now().minusMinutes(5)));
        String rejected = guard(repo).reject(BVID, "太急了").orElseThrow();
        assertTrue(rejected.contains("至少隔 10 分钟"), rejected);

        when(repo.lastSucceededAt()).thenReturn(Optional.of(LocalDateTime.now().minusMinutes(10)));
        assertTrue(guard(repo).reject(BVID, "到点了").isEmpty());
    }

    @Test
    void disabledGuardRejectsEverything() {
        BiliCommentGuard guard = new BiliCommentGuard(repo(), false, 5, 10, 200);
        assertTrue(guard.reject(BVID, "正常一句话").orElseThrow().contains("关掉"));
    }

    @Test
    void recordPersistsBothSuccessAndFailure() {
        BiliCommentLogRepository repo = repo();
        BiliCommentGuard guard = guard(repo);

        guard.record(" BV1xx411c7mD ", 42L, "标题", "评论内容", 7L, null,
                new BilibiliClient.CommentResult(0, "ok", 123L));
        guard.record(BVID, 43L, "标题", "另一条", null, null, null);

        ArgumentCaptor<BiliCommentLog> captor = ArgumentCaptor.forClass(BiliCommentLog.class);
        verify(repo, org.mockito.Mockito.times(2)).save(captor.capture());
        BiliCommentLog ok = captor.getAllValues().get(0);
        assertEquals(BVID, ok.getBvid());
        assertEquals(42L, ok.getAid());
        assertEquals(7L, ok.getRootRpid());
        assertEquals(0L, ok.getParentRpid());
        assertEquals(0, ok.getResultCode());
        assertEquals(123L, ok.getRpid());
        assertTrue(ok.succeeded());
        assertNotNull(ok.getCreatedAt());

        BiliCommentLog failed = captor.getAllValues().get(1);
        assertEquals(-1, failed.getResultCode());
        assertEquals(0L, failed.getRpid());
        assertFalse(failed.succeeded());
    }

    @Test
    void allowsNormalTechWordsContainingTokenOrCryptography() {
        BiliCommentGuard guard = guard(repo());
        assertTrue(guard.reject(BVID, "这个模型 tokens 用得挺省").isEmpty(), "tokens 不是凭据");
        assertTrue(guard.reject(BVID, "让我想起密码学里的哈希").isEmpty(), "密码学是正常词");
        assertNotNull(guard.reject(BVID, "token=abc123").orElse(null), "token=... 仍要拦");
        assertNotNull(guard.reject(BVID, "password: hunter2").orElse(null));
        assertNotNull(guard.reject(BVID, "我的密码是123").orElse(null));
    }
}

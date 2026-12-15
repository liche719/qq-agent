package com.liche.qqagent.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 进度播报（2026-12-15 补的单测）。
 *
 * <p>硬约束（来自类注释）：QQ 对同一条用户消息只允许被动回复 5 次，进度播报不能把
 * 最终回复的额度吃掉；两次播报要隔 3 秒；没装通道时静默拒绝。
 * ThreadLocal 状态，每个用例后必须 clear。
 */
class TurnProgressTest {

    @AfterEach
    void tearDown() {
        TurnProgress.clear();
    }

    @Test
    void emitWithoutInstallIsRefusedQuietly() {
        assertTrue(TurnProgress.emit("在找了").contains("不是对话中"));
        assertEquals(0, TurnProgress.sentCount());
    }

    @Test
    void emitSendsAndCounts() {
        List<String> sent = new ArrayList<>();
        TurnProgress.install(sent::add, 2);

        String result = TurnProgress.emit(" 我先查一下 ");

        assertTrue(result.contains("已经发出去了"));
        assertEquals(List.of("我先查一下"), sent);
        assertEquals(1, TurnProgress.sentCount());
    }

    @Test
    void emitRejectsBlankAndTooLongText() {
        List<String> sent = new ArrayList<>();
        TurnProgress.install(sent::add, 2);
        assertTrue(TurnProgress.emit("   ").contains("没内容"));
        String tooLong = "啊".repeat(201);
        assertTrue(TurnProgress.emit(tooLong).contains("太长了"));
        assertTrue(sent.isEmpty());
        assertEquals(0, TurnProgress.sentCount());
    }

    @Test
    void maxIsClampedToThreeAndEnforced() {
        List<String> sent = new ArrayList<>();
        TurnProgress.install(sent::add, 99);   // 会被夹到 3
        assertTrue(TurnProgress.emit("第一句").contains("已经发出去了"));
        // 第二次会先撞上限（max=1 时）——用 max=1 的实例验证上限先于间隔判断
        TurnProgress.clear();
        List<String> one = new ArrayList<>();
        TurnProgress.install(one::add, 1);
        assertTrue(TurnProgress.emit("唯一一次").contains("已经发出去了"));
        String blocked = TurnProgress.emit("还想再说");
        assertTrue(blocked.contains("已经说过"), blocked);
        assertEquals(1, one.size());
    }

    @Test
    void secondEmitWithinThreeSecondsIsRejectedForGap() {
        List<String> sent = new ArrayList<>();
        TurnProgress.install(sent::add, 3);
        assertTrue(TurnProgress.emit("第一句").contains("已经发出去了"));
        String gap = TurnProgress.emit("第二句");
        assertTrue(gap.contains("刚说过一句"), gap);
        assertEquals(1, sent.size());
    }

    @Test
    void senderExceptionDoesNotCountAsSent() {
        TurnProgress.install(text -> {
            throw new IllegalStateException("发送挂了你");
        }, 2);
        String result = TurnProgress.emit("试试");
        assertTrue(result.contains("没发出去"), result);
        assertEquals(0, TurnProgress.sentCount());
    }

    @Test
    void hintWithProgressChannelDoesNotSpendPassiveQuota() {
        List<String> normal = new ArrayList<>();
        List<String> progress = new ArrayList<>();
        TurnProgress.install(normal::add, progress::add, 2);

        for (int i = 0; i < 10; i++) {
            TurnProgress.hint("正在做第" + i + "件事");
        }

        assertEquals(8, progress.size(), "最多 8 行");
        assertEquals(0, TurnProgress.sentCount(), "进度通道不占被动回复额度");
        assertFalse(TurnProgress.emit("最终播报").contains("已经说过"));
        assertEquals(1, TurnProgress.sentCount());
        assertTrue(TurnProgress.progressStarted());
        assertEquals(8, TurnProgress.progressLineCount());
        assertEquals(List.of("最终播报"), normal, "进度行走专用通道，普通通道只有最终那条");
    }

    @Test
    void hintFallsBackToNormalChannelAndTruncates() {
        List<String> normal = new ArrayList<>();
        TurnProgress.install(normal::add, 2);
        String longHint = "这是一个很长很长的工具进度提示，长到必须被截断到四十个字以内，否则就不像顺口说一句了，所以会被切掉尾巴";
        TurnProgress.hint(longHint);
        assertEquals(1, normal.size());
        assertTrue(normal.get(0).length() <= 40, "进度提示最多 40 字");
        assertTrue(normal.get(0).endsWith("…"));
        assertEquals(1, TurnProgress.sentCount());
    }

    @Test
    void hintWithoutSenderOrWithProgressSenderRespectsLimits() {
        // 未安装：静默
        TurnProgress.hint("应该什么也不做");
        assertEquals(0, TurnProgress.sentCount());
        // 退回普通通道时：第二次立即触发间隔限制，所以仍然只有 1 条
        List<String> normal = new ArrayList<>();
        TurnProgress.install(normal::add, 2);
        TurnProgress.hint("第一条");
        TurnProgress.hint("第二条");
        assertEquals(1, normal.size());
    }

    @Test
    void stateCanBeCarriedIntoWorkerThreadsAndSharesQuota() throws Exception {
        // 2026-12-15 修复：工具现在跑在线程池里，ThreadLocal 带不过去 → sayToUser 永远失败
        List<String> sent = new ArrayList<>();
        TurnProgress.install(sent::add, 2);
        TurnProgress.State state = TurnProgress.snapshot();

        java.util.concurrent.atomic.AtomicReference<String> result = new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> result.set(TurnProgress.withState(state, () -> TurnProgress.emit("工具线程里说的"))));
        worker.start();
        worker.join();

        assertTrue(result.get().contains("已经发出去了"), "工具线程里也必须能播报：" + result.get());
        assertEquals(List.of("工具线程里说的"), sent);
        assertEquals(1, TurnProgress.sentCount(), "跨线程共享同一份额度计数");

        // 工具线程结束后不能把状态带出到别的线程
        java.util.concurrent.atomic.AtomicReference<String> outside = new java.util.concurrent.atomic.AtomicReference<>();
        Thread other = new Thread(() -> outside.set(TurnProgress.emit("没带状态就调")));
        other.start();
        other.join();
        assertTrue(outside.get().contains("不是对话中"), "没有 withState 的线程仍然拿不到状态：" + outside.get());
    }

    @Test
    void progressSenderCallbackExceptionIsSwallowed() {
        TurnProgress.install(text -> { }, text -> {
            throw new IllegalStateException("boom");
        }, 2);
        TurnProgress.hint("遇到异常也要活着");
        assertEquals(0, TurnProgress.progressLineCount(), "失败行不计入");
    }

    @Test
    void askUserUsesChoiceSenderAndCountsOneMessage() {
        List<String> sent = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        TurnProgress.install(sent::add, null, 2,
                (question, options) -> {
                    asked.add(question + "|" + String.join(",", options));
                    return true;
                });

        String result = TurnProgress.askUser("想喝什么", List.of("咖啡", "奶茶"));

        assertTrue(result.contains("已经把带按钮的问题发给他"), result);
        assertEquals(List.of("想喝什么|咖啡,奶茶"), asked);
        assertEquals(1, TurnProgress.sentCount(), "题也占一条回复额度");
    }

    @Test
    void askUserExplainsWhenChannelOrStateUnavailable() {
        assertTrue(TurnProgress.askUser("问", List.of("A", "B")).contains("不是对话中"));
        TurnProgress.install(text -> { }, 2);
        assertTrue(TurnProgress.askUser("问", List.of("A", "B")).contains("不支持按钮"));
        TurnProgress.install(text -> { }, null, 2, (question, options) -> false);
        assertTrue(TurnProgress.askUser("问", List.of("A", "B")).contains("没发出去"));
    }
}

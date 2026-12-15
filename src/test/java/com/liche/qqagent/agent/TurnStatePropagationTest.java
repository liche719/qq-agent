package com.liche.qqagent.agent;

import com.liche.qqagent.media.DrawBudget;
import com.liche.qqagent.self.SelfTurnMark;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具跨线程执行时的“本轮线程状态”传播（2026-12-15）。
 *
 * <p>背景：工具现在跑在线程池里（超时隔离 + 并行），VoiceOutbox / DrawBudget / SelfTurnMark
 * 原来都是 ThreadLocal，各线程各看各的：
 * <ul>
 *   <li>sendVoice(atEnd=true) 的 put 在工具线程、drain 在对话线程 → 语音凭空消失；</li>
 *   <li>DrawBudget 每轮 reset 在对话线程、tryConsume 在工具线程 → 一轮一张形同虚设；</li>
 *   <li>SelfTurnMark 在工具线程永远是 null → 自主轮的额度被算成用户的。</li>
 * </ul>
 */
class TurnStatePropagationTest {

    @AfterEach
    void cleanup() {
        TurnProgress.clear();
        VoiceOutbox.clear();
        DrawBudget.reset();
        SelfTurnMark.clear();
    }

    @Test
    void voiceOutboxPutFromWorkerThreadIsVisibleOnTurnThread() throws Exception {
        VoiceOutbox.clear();
        AtomicReference<String> box = VoiceOutbox.snapshot();
        Thread worker = new Thread(() -> VoiceOutbox.withState(box, () -> {
            VoiceOutbox.put("http://voice.example/a.mp3");
            return null;
        }));
        worker.start();
        worker.join();

        assertTrue(VoiceOutbox.has(), "工具线程放的语音，对话线程必须能看到");
        assertEquals("http://voice.example/a.mp3", VoiceOutbox.drain());
        assertFalse(VoiceOutbox.has());
    }

    @Test
    void drawBudgetCounterIsSharedAcrossThreads() throws Exception {
        DrawBudget.reset();
        int[] budget = DrawBudget.snapshot();
        AtomicReference<Boolean> first = new AtomicReference<>();
        Thread worker = new Thread(() -> first.set(
                DrawBudget.withState(budget, () -> DrawBudget.tryConsume(1))));
        worker.start();
        worker.join();

        assertTrue(first.get());
        assertFalse(DrawBudget.tryConsume(1), "主线程必须看到工具线程已经用掉的那张");
        assertEquals(1, DrawBudget.used());
    }

    @Test
    void selfTurnMarkIsVisibleInWorkerButDoesNotLeak() throws Exception {
        SelfTurnMark.install();
        Boolean mark = SelfTurnMark.snapshot();
        AtomicReference<Boolean> inside = new AtomicReference<>();
        Thread worker = new Thread(() -> inside.set(SelfTurnMark.withState(mark, SelfTurnMark::active)));
        worker.start();
        worker.join();
        assertTrue(inside.get(), "自主轮里工具线程必须知道这是自主轮");

        AtomicReference<Boolean> outside = new AtomicReference<>();
        Thread other = new Thread(() -> outside.set(SelfTurnMark.active()));
        other.start();
        other.join();
        assertFalse(outside.get(), "没有 withState 的线程不能被误判成自主轮");
    }
}

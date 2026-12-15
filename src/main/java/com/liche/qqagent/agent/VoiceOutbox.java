package com.liche.qqagent.agent;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 语音"暂存箱"（2026-10-22）——语音合成完先不急着发，**等这一轮的文字都发完再发**，
 * 这样"最后给我发条语音"才是字面意义上的最后一条。
 *
 * <p>为什么要改：语音原本是工具调用时立刻发出去的，而文字总结是最后一步生成的——
 * 结果语音总在文字前面。用户明确说过"我让它最后给我发语音，顺序明显不对"。
 *
 * <p>实现是 ThreadLocal：一轮对话跑在同一个线程上，工具和发送阶段都能看到。
 *
 * <p><b>2026-12-15 修</b>：工具现在跑在工具线程池里，{@code put()} 在工具线程、{@code drain()} 在对话线程，
 * ThreadLocal 各看各的——"排到最后发"的语音会凭空消失。底层改成一个共享的 {@link AtomicReference}，
 * 由 {@code AgentLoop} 在线程边界用 {@link #withState} 带过去（同一轮仍是同一个暂存箱）。
 */
public final class VoiceOutbox {

    private static final ThreadLocal<AtomicReference<String>> PENDING =
            ThreadLocal.withInitial(AtomicReference::new);

    private VoiceOutbox() {
    }

    /** 暂存一条待发的语音地址（后到的覆盖先到的——一轮只说一条） */
    public static void put(String audioUrl) {
        if (audioUrl != null && !audioUrl.isBlank()) {
            PENDING.get().set(audioUrl);
        }
    }

    public static boolean has() {
        return PENDING.get().get() != null;
    }

    /** 取走待发语音（取走即清空） */
    public static String drain() {
        return PENDING.get().getAndSet(null);
    }

    public static void clear() {
        PENDING.get().set(null);
    }

    /** 抓下当前线程的暂存箱引用（工具跨线程执行时带过去） */
    static AtomicReference<String> snapshot() {
        return PENDING.get();
    }

    /** 在任意线程里使用同一份暂存箱（同一轮共享，结束后恢复该线程原来的引用） */
    static <T> T withState(AtomicReference<String> state, Supplier<T> action) {
        if (state == null) {
            return action.get();
        }
        AtomicReference<String> previous = PENDING.get();
        PENDING.set(state);
        try {
            return action.get();
        } finally {
            PENDING.set(previous);
        }
    }
}

package com.liche.qqagent.media;

import java.util.function.Supplier;

/**
 * 每轮画图张数上限（2026-10-24）。
 *
 * <p>起因很具体：用户说"按照你的这个形象画一张"，笨鱼连画三张都不像，被说"没让你画图！"之后
 * **还接着画第四张**。它没有"这一轮已经画过了"的概念，所以用线程本地计数器兜住：
 * 一轮最多 1 张，想再画得等下一轮（用户下一句话）。
 *
 * <p>用 ThreadLocal：一轮对话跑在同一线程，{@code AgentLoop} 每轮开始时 {@link #reset()}。
 *
 * <p><b>2026-12-15 修</b>：工具现在跑在工具线程池里，{@code reset()} 在对话线程、{@code tryConsume()}
 * 在工具线程——计数器各算各的，"一轮一张"等于没生效（工具线程上还会残留上一次的计数）。
 * 现在由 {@code AgentLoop} 用 {@link #snapshot()} / {@link #withState} 把同一份计数数组带进工具线程。
 */
public final class DrawBudget {

    private static final ThreadLocal<int[]> USED = ThreadLocal.withInitial(() -> new int[]{0});

    private DrawBudget() {
    }

    public static void reset() {
        USED.remove();
    }

    /** 还有额度就消耗一张并返回 true */
    public static boolean tryConsume(int maxPerTurn) {
        int[] used = USED.get();
        if (used[0] >= Math.max(1, maxPerTurn)) {
            return false;
        }
        used[0]++;
        return true;
    }

    public static int used() {
        return USED.get()[0];
    }

    /** 抓下当前线程的本轮额度计数器（工具跨线程执行时带过去） */
    public static int[] snapshot() {
        return USED.get();
    }

    /** 在任意线程里共用同一份额度计数器；结束时恢复该线程原来的计数器（池线程会被复用） */
    public static <T> T withState(int[] state, Supplier<T> action) {
        if (state == null) {
            return action.get();
        }
        int[] previous = USED.get();
        USED.set(state);
        try {
            return action.get();
        } finally {
            USED.set(previous);
        }
    }
}

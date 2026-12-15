package com.liche.qqagent.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 一轮对话里的**进度播报**（2026-10-20 加）。
 *
 * <p>用户的原话：「笨鱼不一定每次只回复我一条／一段话，可以分开回复，而且在长任务场景下很实用
 * ——先回复我一句，然后再去找，甚至找的半路途中也可以给我发消息／汇报进度」。
 *
 * <p>为什么做成 ThreadLocal 而不是给工具注入：工具是单例 Bean，而"这一轮该往哪个会话、
 * 哪条消息上发"是**每一轮都不一样的**。工具在 {@code AgentLoop} 的同一线程里被调用，
 * 所以线程本地是最小的传递方式（也自动隔离并发会话）。
 *
 * <p><b>硬限制（必须守）</b>：QQ 机器人对**同一条用户消息**只允许被动回复 5 次
 * （{@code msg_seq} 1~5，见 {@code QqChannel#buildMessageBody}）。最终那条总结也要占一次，
 * 所以进度播报最多留 3 次，超了不发（否则平台直接拒，还会污染日志）。
 */
public final class TurnProgress {

    private static final Logger log = LoggerFactory.getLogger(TurnProgress.class);

    /** 默认每轮最多播报几次（最终回复还要占一次，QQ 一条消息总共只认 5 次） */
    static final int DEFAULT_MAX = 2;
    /** 两次播报之间至少隔这么久，防刷屏 */
    private static final long MIN_GAP_MILLIS = 3000;
    /** 单条最长（长了不像"顺口说一句"，而且浪费被动额度） */
    private static final int MAX_CHARS = 200;
    /** 工具进度提示更短：它只是一句"我在干嘛" */
    private static final int HINT_MAX_CHARS = 40;
    /** 一条进度消息里最多追加几行（流式消息只算 1 条额度，所以可以多行，但别成流水账） */
    private static final int MAX_HINT_LINES = 8;

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private TurnProgress() {
    }

    /** 发一道带选项按钮的选择题（2026-12-15）：由通道实现，返回是否发出 */
    @FunctionalInterface
    public interface ChoiceSender {
        boolean send(String question, java.util.List<String> options);
    }

    static final class State {
        final Consumer<String> sender;
        /** 工具进度走这条通道（QQ 上是一条可更新的流式消息，最后撤回） */
        final Consumer<String> progressSender;
        final int max;
        final AtomicInteger sent;
        /** 进度行数（流式消息内容只追加，不占被动回复额度） */
        final AtomicInteger progressLines = new AtomicInteger();
        final AtomicLong lastAt = new AtomicLong(0);
        /** 选择题按钮通道；null = 该通道不支持 */
        final ChoiceSender choiceSender;

        State(Consumer<String> sender, Consumer<String> progressSender, int max, int alreadySent,
              ChoiceSender choiceSender) {
            this.sender = sender;
            this.progressSender = progressSender;
            this.max = max;
            this.sent = new AtomicInteger(alreadySent);
            this.choiceSender = choiceSender;
        }
    }

    /**
     * 抓下当前线程上的本轮进度状态（没有则返回 null）。
     *
     * <p><b>为什么需要它（2026-12-15 修）</b>：工具现在跑在工具线程池里（{@code AgentLoop.executeOne}
     * 提交到 {@code toolTimeoutPool}，只读工具还会在 {@code tool-parallel} 池里并行），而
     * {@code CURRENT} 是 ThreadLocal——{@code sayToUser} 在工具线程里读到的永远是 null，
     * 于是每次都返回"现在不是对话中，没有可以播报的对象"。生产日志里 11:07:17 那次就是这么失败的。
     * 捕获后在每个线程边界用 {@link #withState} 恢复同一份 State（计数器共享，仍按同一轮算额度）。
     */
    static State snapshot() {
        return CURRENT.get();
    }

    /** 在任意线程里带着同一份本轮进度状态执行；结束时恢复该线程原来的状态（池线程会被复用） */
    static <T> T withState(State state, java.util.function.Supplier<T> action) {
        if (state == null) {
            return action.get();
        }
        State previous = CURRENT.get();
        CURRENT.set(state);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** 装上一轮的播报通道（{@code AgentOrchestrator} 在调模型前装，finally 里清） */
    public static void install(Consumer<String> sender) {
        install(sender, null, DEFAULT_MAX);
    }

    public static void install(Consumer<String> sender, int max) {
        install(sender, null, max);
    }

    /**
     * @param progressSender 工具进度专用通道（QQ 上是一条可更新的流式消息，最后撤回）；
     *                       为 null 时退化到普通发送，并受 {@code max} 限制
     */
    public static void install(Consumer<String> sender, Consumer<String> progressSender, int max) {
        install(sender, progressSender, max, null);
    }

    /** 带选择题按钮通道的安装版本（2026-12-15） */
    public static void install(Consumer<String> sender, Consumer<String> progressSender, int max,
                               ChoiceSender choiceSender) {
        if (sender == null) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(new State(sender, progressSender, Math.max(1, Math.min(3, max)), 0, choiceSender));
    }

    /** 已经播报过几次（最终回复那边可以据此算还能发几条） */
    public static int sentCount() {
        State state = CURRENT.get();
        return state == null ? 0 : state.sent.get();
    }

    /** 进度消息是否已经发过（发过就占了 1 条被动回复额度，算最终气泡时要扣掉） */
    public static boolean progressStarted() {
        State state = CURRENT.get();
        return state != null && state.progressLines.get() > 0;
    }

    /** 这一轮发了几条进度消息（每条各占 1 次被动回复，算最终气泡时要扣掉） */
    public static int progressLineCount() {
        State state = CURRENT.get();
        return state == null ? 0 : state.progressLines.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 进度条专用通道（2026-10-22）：给"工具跑太久、进度条一动不动"时的心跳用。
     *
     * <p>心跳在**另一个线程**上发，ThreadLocal 拿不到，所以要把通道本身取出去，
     * 由调用方在自己的定时任务里用。
     */
    public static Consumer<String> progressSender() {
        State state = CURRENT.get();
        return state == null ? null : state.progressSender;
    }

    /**
     * 工具进度提示（2026-10-22）——**程序自动发**，不是模型决定。
     *
     * <p>用户的原话：<i>「笨鱼在做什么我不知道，所以不能靠看到它在做什么来动态调整」</i>。
     * 所以在慢工具（看视频、翻网页、搜索）开始前，先发一句「正在看视频…」，
     * 让他知道进度，也能据此决定要不要补一句话。
     *
     * <p>和 {@link #emit} 共用同一份额度，所以最多也就 2 条；间隔不够、额度用完都静默跳过
     * ——进度提示是锦上添花，不能因为它把最终回复的额度吃掉。
     */
    public static void hint(String text) {
        State state = CURRENT.get();
        if (state == null || text == null || text.isBlank()) {
            return;
        }
        String message = text.trim();
        if (message.length() > HINT_MAX_CHARS) {
            message = message.substring(0, HINT_MAX_CHARS - 1) + "…";
        }
        // 有专用进度通道（QQ 流式消息）时：只追加、不占被动回复额度，最后统一撤回
        if (state.progressSender != null) {
            if (state.progressLines.get() >= MAX_HINT_LINES) {
                return;
            }
            try {
                state.progressSender.accept(message);
                state.progressLines.incrementAndGet();
                log.info("工具进度（第 {} 行）：{}", state.progressLines.get(), message);
            } catch (RuntimeException exception) {
                log.warn("工具进度发送失败：{}", exception.getMessage());
            }
            return;
        }
        // 没有进度通道就退回普通消息：受额度和间隔限制
        if (state.sent.get() >= state.max) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = state.lastAt.get();
        if (last > 0 && now - last < MIN_GAP_MILLIS) {
            return;
        }
        try {
            state.sender.accept(message);
            state.sent.incrementAndGet();
            state.lastAt.set(now);
            log.info("工具进度提示（第 {} 次）：{}", state.sent.get(), message);
        } catch (RuntimeException exception) {
            log.warn("工具进度提示发送失败：{}", exception.getMessage());
        }
    }

    /**
     * 让工具发一道带按钮的选择题（2026-12-15）。
     *
     * @return 给模型看的一句话：发出去了 / 为什么没发（它会照实转述或改用文字问）
     */
    public static String askUser(String question, java.util.List<String> options) {
        State state = CURRENT.get();
        if (state == null) {
            return "现在不是对话中，没有可以提问的对象——但这不代表对话结束。";
        }
        if (state.choiceSender == null) {
            return "当前通道不支持按钮提问，请直接在回复里用文字问他。";
        }
        String cleaned = question == null ? "" : question.strip();
        if (cleaned.isEmpty() || options == null || options.size() < 2) {
            return "选择题至少要有问题和两个选项。";
        }
        try {
            boolean sent = state.choiceSender.send(cleaned, options);
            if (!sent) {
                return "提问按钮没发出去（通道不支持或发送失败）；请直接在回复里用文字问他。";
            }
            state.sent.incrementAndGet();
            log.info("已发送选择题（第 {} 条消息）：{}（{} 个选项）", state.sent.get(), cleaned, options.size());
            return "已经把带按钮的问题发给他了；这一轮简短收尾即可（比如「你点一下或者回我数字都行」），"
                    + "别在正文里重复列选项。";
        } catch (RuntimeException exception) {
            log.warn("发送选择题失败：{}", exception.getMessage());
            return "提问按钮没发出去；请直接在回复里用文字问他。";
        }
    }

    /**
     * 发一条进度，然后**继续干活**。
     *
     * @return 给模型看的一句话：发出去了 / 为什么没发（它会照实转述或直接忽略）
     */
    public static String emit(String text) {
        State state = CURRENT.get();
        if (state == null) {
            // 自主模块跑的那轮没有"用户正在等"这回事，静默拒绝即可。
            // 文案要明确"不代表对话结束"（2026-12-15）：原来只说"现在不是对话中"，模型收到后
            // 容易把它当成会话结束、直接收尾回一句（生产 11:07 的"该继续画却不画了"就发生在这之后）。
            return "现在不是对话中，没有可以播报的对象——但这不代表对话结束，该继续做的事照常做完，最后正常回复即可。";
        }
        String message = text == null ? "" : text.trim();
        if (message.isEmpty()) {
            return "没内容可发。";
        }
        if (message.length() > MAX_CHARS) {
            return "太长了（" + message.length() + " 字），播报只说一句短的（≤" + MAX_CHARS + " 字）。";
        }
        if (state.sent.get() >= state.max) {
            return "这一轮已经说过 " + state.sent.get() + " 次了，别再打断他——把手上的事做完，"
                    + "最后一次性说清楚。";
        }
        long now = System.currentTimeMillis();
        long last = state.lastAt.get();
        if (last > 0 && now - last < MIN_GAP_MILLIS) {
            return "刚说过一句，隔 " + ((MIN_GAP_MILLIS - (now - last)) / 1000 + 1)
                    + " 秒再说（别连着刷屏）。";
        }
        try {
            state.sender.accept(message);
            state.sent.incrementAndGet();
            state.lastAt.set(now);
            log.info("进度播报（第 {} 次）：{}", state.sent.get(),
                    message.length() > 60 ? message.substring(0, 60) + "…" : message);
            return "已经发出去了，继续干活。";
        } catch (RuntimeException exception) {
            log.warn("进度播报失败：{}", exception.getMessage());
            return "没发出去（" + exception.getMessage() + "），别重试，继续手上的事。";
        }
    }
}

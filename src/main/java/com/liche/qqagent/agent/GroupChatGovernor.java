package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 群聊节奏状态与「自主额度」（2026-12-16 第七版：回不回交给 LLM，代码不再用概率拦截消息）。
 *
 * <p>v7 起这里只做三件事：
 * <ul>
 *   <li><b>记录活跃时间</b>：哥哥在群里/私聊说过话 → {@link #recordHumanMessage(String)}；</li>
 *   <li><b>小时自主额度</b>：每个整点小时随机 {@code [groupHourlyQuotaMin, groupHourlyQuotaMax]}（默认 0~10）。
 *       只用于**主动**找姐姐/回姐姐/自己开话题；回哥哥不占。额度写进提示词交给 LLM 自觉控制（软预算），
 *       不再因为额度/概率/冷却把消息拦在 LLM 之外——每条消息都会送到 LLM，由她决定回不回（可只输出 {@code [不回]}）；</li>
 *   <li><b>自己开话题</b>：{@link #tryAcquireProactive(String)} 是硬闸门（安静够久 + 你活跃 + 额度有剩 + 间隔 + 随机）。</li>
 * </ul>
 * 状态放内存：单实例够用；重启后额度重新随机、活跃时间清空（重启后你再说句话就恢复）。
 */
@Component
public class GroupChatGovernor {

    private static final Logger log = LoggerFactory.getLogger(GroupChatGovernor.class);
    private static final DateTimeFormatter HOUR_LABEL = DateTimeFormatter.ofPattern("HH:00");

    public record Decision(boolean allowed, String reason) {
        public static Decision allow() {
            return new Decision(true, "ok");
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason);
        }
    }

    /** 给提示词用的额度状态：本小时自主额度多少、已用多少、还剩多少、离下一个整点还有几分钟 */
    public record QuotaStatus(int quota, int used, int remaining, int minutesLeft, String hourLabel) {
        public String describe() {
            return hourLabel + " 这小时自主额度：" + used + "/" + quota + " 条已用，还剩 " + remaining
                    + " 条，距下一个整点还有 " + minutesLeft + " 分钟";
        }
    }

    private static final class State {
        long lastHumanAt;
        long lastProactiveAt;
        String hourKey;
        int hourQuota;
        int hourUsed;
    }

    private final AgentSettingsService settings;
    private final Random random;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /** Spring 用这个构造器注入；另一个包内构造器只给测试用（固定种子）——必须标 @Autowired，否则 Spring 看到两个构造器会报 No default constructor */
    @org.springframework.beans.factory.annotation.Autowired
    public GroupChatGovernor(AgentSettingsService settings) {
        this(settings, ThreadLocalRandom.current());
    }

    /** 测试用：可注入固定种子的 Random 控制随机值 */
    GroupChatGovernor(AgentSettingsService settings, Random random) {
        this.settings = settings;
        this.random = random == null ? ThreadLocalRandom.current() : random;
    }

    /** 哥哥在群里/私聊发了言：刷新活跃时间（私聊=在线） */
    public synchronized void recordHumanMessage(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        states.computeIfAbsent(conversationId, key -> new State()).lastHumanAt = System.currentTimeMillis();
    }

    /**
     * 一条机器人消息交给了小汐的 LLM：算一次"主动交流"机会，消耗 1 条自主额度（额度为 0 时不扣、也不会拦消息）。
     * 不管她最后回不回都扣——思考本身占了一次机会；回哥哥不扣。
     */
    public synchronized void recordBotTurn(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        State state = state(conversationId, System.currentTimeMillis());
        if (state.hourUsed < state.hourQuota) {
            state.hourUsed++;
        }
    }

    /**
     * 你安静时自己开话题（小汐先找姐姐）：以"你最近还在活跃窗口内"为前提（离线/很久没动静不烧额度），
     * 距上次自己开话题 ≥ {@code groupProactiveMinIntervalMinutes}，本小时自主额度有剩，并且这次随机命中
     * {@code groupProactiveChancePercent}（每 60 秒检查一次）。允许时消耗 1 条自主额度并记 lastProactiveAt。
     * "群里安静了多久"由 QqChannel 按最后一条群消息时间判断。
     */
    public synchronized Decision tryAcquireProactive(String conversationId) {
        if (conversationId == null || conversationId.isBlank() || settings == null) {
            return Decision.deny("缺会话/设置");
        }
        if (!settings.groupProactiveChatEnabled()) {
            return Decision.deny("未开启自己开话题");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        int activeWindow = settings.groupBotChatHumanWindowMinutes();
        if (activeWindow > 0) {
            if (state.lastHumanAt <= 0) {
                return Decision.deny("你还没出现过，不自己开话题");
            }
            long idleMinutes = (now - state.lastHumanAt) / 60_000L;
            if (idleMinutes > activeWindow) {
                return Decision.deny("你已经 " + idleMinutes + " 分钟没动静（超出活跃窗口），不自己开话题");
            }
        }
        int minInterval = settings.groupProactiveMinIntervalMinutes();
        if (minInterval > 0 && state.lastProactiveAt > 0
                && now - state.lastProactiveAt < minInterval * 60_000L) {
            return Decision.deny("离上次自己开话题还不到 " + minInterval + " 分钟");
        }
        if (state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时自主额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
        }
        int chance = settings.groupProactiveChancePercent();
        if (chance <= 0 || random.nextInt(100) >= chance) {
            return Decision.deny("这次随机没想聊（" + chance + "%）");
        }
        state.lastProactiveAt = now;
        state.hourUsed++;
        log.info("[群聊闸门] 允许自己开话题 conv={} 本小时自主={}/{}", conversationId, state.hourUsed, state.hourQuota);
        return Decision.allow();
    }

    /** 给提示词用：当前整点小时的自主额度状态 */
    public synchronized QuotaStatus quotaStatus(String conversationId) {
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        int remaining = Math.max(0, state.hourQuota - state.hourUsed);
        LocalDateTime time = LocalDateTime.now();
        int minutesLeft = 60 - time.getMinute();
        String label = time.format(HOUR_LABEL) + "–" + time.plusHours(1).format(HOUR_LABEL);
        return new QuotaStatus(state.hourQuota, state.hourUsed, remaining, minutesLeft, label);
    }

    public synchronized void reset(String conversationId) {
        if (conversationId != null) {
            states.remove(conversationId);
        }
    }

    /** 取/初始化本小时状态：跨整点时重新随机额度（[min, max] 含端点） */
    private State state(String conversationId, long now) {
        State state = states.computeIfAbsent(conversationId, key -> new State());
        LocalDateTime time = LocalDateTime.now();
        String key = time.toLocalDate() + "#" + time.getHour();
        if (!key.equals(state.hourKey)) {
            int min = settings == null ? 0 : settings.groupHourlyQuotaMin();
            int max = settings == null ? 10 : settings.groupHourlyQuotaMax();
            int span = Math.max(0, max - min) + 1;
            state.hourQuota = min + random.nextInt(span);
            state.hourUsed = 0;
            state.hourKey = key;
            log.info("[群聊闸门] 新整点小时 {} 随机自主额度={} conv={}", key, state.hourQuota, conversationId);
        }
        return state;
    }
}

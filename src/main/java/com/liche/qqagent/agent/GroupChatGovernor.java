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
 * 群聊节奏闸门（2026-12-15 第四版：两个机器人平等、各算各的）。
 *
 * <p>规则（都可在设置页调）：
 * <ul>
 *   <li><b>回机主</b>：不需要 @——@ 或直接叫名字必回（不受间隔/额度限制）；普通消息按
 *       {@code groupReplyCooldownSeconds}（6s）间隔；并有 {@code groupHumanSkipPercent}（默认 10%）概率
 *       这轮"不想回/在忙"；不占自主额度。</li>
 *   <li><b>自己在群里"主动"说话</b>（回另一个机器人的话、私聊后去群里冒泡、以后主动开话题）：
 *       每个整点小时随机额度 {@code [groupHourlyQuotaMin, groupHourlyQuotaMax]}（默认 0~10），
 *       用完就安静到下一个整点；回机器人另有 {@code groupBotChatCooldownSeconds}（45s）冷却、
 *       {@code groupBotChatHumanWindowMinutes}（30 分钟）机主活跃窗口、没被点名时 {@code groupBotChatChancePercent} 概率。</li>
 *   <li>两个机器人**各算各的额度**：笨鱼这份在内存里；姐姐那份由她自己的插件中间件管。</li>
 * </ul>
 * 状态放内存：单实例足够；重启后"没有最近的人类消息"→ 机器人互聊默认静默，直到机主再次说话。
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

    /** 给提示词用的额度状态：本小时自主发言额度多少、已用多少、还剩多少、离下一个整点还有几分钟 */
    public record QuotaStatus(int quota, int used, int remaining, int minutesLeft, String hourLabel) {
        public String describe() {
            return hourLabel + " 这小时自主额度：" + used + "/" + quota + " 条已用，还剩 " + remaining
                    + " 条，距下一个整点还有 " + minutesLeft + " 分钟";
        }
    }

    private static final class State {
        long lastHumanAt;
        long lastHumanReplyAt;
        long lastBotReplyAt;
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

    /** 人类在群里发了言：刷新活跃时间 */
    public synchronized void recordHumanMessage(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        states.computeIfAbsent(conversationId, key -> new State()).lastHumanAt = System.currentTimeMillis();
    }

    /**
     * 回哥哥的消息：小汐是**保底**——普通消息一律要回（没有随机不回）；@ 或叫名字必回；
     * 唯一会"晚一点"的情况是 6s 最小间隔——由 QqChannel 挂起并在间隔到了以后补回（不丢消息）。
     *
     * @param direct 是否 @ 了小汐 / 直接叫了她的名字（不受间隔限制）
     */
    public synchronized Decision tryAcquireHumanReply(String conversationId, boolean direct) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        if (direct) {
            state.lastHumanReplyAt = now;
            return Decision.allow();
        }
        // 回哥哥的间隔只看"上次回哥哥"——回姐姐的话/冒泡不占也不拖慢回哥哥的节奏
        int cooldown = settings == null ? 0 : settings.groupReplyCooldownSeconds();
        if (cooldown > 0 && state.lastHumanReplyAt > 0 && now - state.lastHumanReplyAt < cooldown * 1000L) {
            long waitSeconds = (cooldown * 1000L - (now - state.lastHumanReplyAt) + 999L) / 1000L;
            return Decision.deny("离上次回哥哥还差 " + waitSeconds + " 秒（间隔 " + cooldown + " 秒）");
        }
        state.lastHumanReplyAt = now;
        return Decision.allow();
    }

    /** 离"能回普通消息"还差多少毫秒（0 = 现在就能回）；QqChannel 用它决定挂起还是立即回 */
    public synchronized long humanCooldownRemainingMillis(String conversationId) {
        if (conversationId == null || conversationId.isBlank() || settings == null) {
            return 0L;
        }
        int cooldown = settings.groupReplyCooldownSeconds();
        if (cooldown <= 0) {
            return 0L;
        }
        State state = states.get(conversationId);
        if (state == null || state.lastHumanReplyAt <= 0) {
            return 0L;
        }
        long remaining = state.lastHumanReplyAt + cooldown * 1000L - System.currentTimeMillis();
        return Math.max(0L, remaining);
    }

    /** 要不要回这条**机器人**消息；允许时当场消耗 1 条自主额度。 */
    public synchronized Decision tryAcquireBotReply(String conversationId, boolean explicitlyAddressed) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        if (settings == null || !settings.groupReplyBots()) {
            return Decision.deny("未开启接机器人消息（groupReplyBots=false）");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        int humanWindow = settings.groupBotChatHumanWindowMinutes();
        if (humanWindow > 0) {
            if (state.lastHumanAt <= 0) {
                return Decision.deny("机主最近没在群里说话，机器人不互聊");
            }
            long idleMinutes = (now - state.lastHumanAt) / 60_000L;
            if (idleMinutes > humanWindow) {
                return Decision.deny("机主已经 " + idleMinutes + " 分钟没在群里说话，机器人自动静默");
            }
        }
        int cooldownSeconds = settings.groupBotChatCooldownSeconds();
        if (cooldownSeconds > 0 && state.lastBotReplyAt > 0
                && now - state.lastBotReplyAt < cooldownSeconds * 1000L) {
            return Decision.deny("离上次回机器人还不到 " + cooldownSeconds + " 秒");
        }
        if (state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时自主额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
        }
        if (!explicitlyAddressed) {
            int chance = settings.groupBotChatChancePercent();
            if (chance <= 0) {
                return Decision.deny("没被点名，不接话（概率 0%）");
            }
            if (random.nextInt(100) >= chance) {
                return Decision.deny("没被点名，这次随机没命中（" + chance + "%）");
            }
        }
        state.lastBotReplyAt = now;
        state.hourUsed++;
        log.info("[群聊闸门] 允许回机器人 conv={} mentioned={} 本小时自主={}/{}",
                conversationId, explicitlyAddressed, state.hourUsed, state.hourQuota);
        return Decision.allow();
    }

    /**
     * 自主发言（私聊后去群里冒泡等）：消耗 1 条当小时自主额度，不要求机主最近在群里说话
     * （他正在私聊就是在线）。
     */
    public synchronized Decision tryAcquireAutonomous(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        if (state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时自主额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
        }
        state.hourUsed++;
        return Decision.allow();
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

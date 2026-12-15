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
 * 群聊节奏闸门（2026-12-15 第三版）：不靠"你 @ 谁"来开关，而是按**在线状态 + 发言频率 + 随机额度**动态调节。
 *
 * <p>规则（都可在设置页调）：
 * <ul>
 *   <li><b>你在不在线</b>：机主最近 {@code groupBotChatHumanWindowMinutes} 分钟在群里说过话才算在线；
 *       离线超窗后机器人互聊自动静默、也不叫姐姐。</li>
 *   <li><b>每小时随机额度</b>：按整点小时分割，每个小时随机给 {@code [min, max]} 条（默认 0~10）群聊额度；
 *       笨鱼每次发言消耗 1 条，叫姐姐时预留 1 条（姐姐的回复占这条）；额度用完就安静到下一个整点。
 *       被机主 @ 时不受额度/冷却限制（仍计入已用）。</li>
 *   <li><b>说话间隔</b>：两次发言至少隔 {@code groupReplyCooldownSeconds} 秒（默认 6；被 @ 可突破）；
 *       回机器人另有 {@code groupBotChatCooldownSeconds} 秒冷却（默认 45）。</li>
 *   <li><b>叫姐姐</b>：只有本轮被授权（机主叫姐姐 → 必定授权；否则按 {@code sisterInviteChancePercent} 随机，
 *       默认 40%）且过了 {@code sisterInviteCooldownSeconds} 冷却（默认 45）才真的 @ 到她；
 *       一次回复最多叫一次。</li>
 *   <li><b>私聊冒泡</b>：机主私聊后按 {@code groupPrivateChimePercent} 随机（默认 30）到群里发一句，
 *       同样消耗当小时额度。</li>
 * </ul>
 * 状态放内存：单实例足够；重启后"没有最近的人类消息"→ 默认静默，直到机主再次说话。
 */
@Component
public class GroupChatGovernor {

    private static final Logger log = LoggerFactory.getLogger(GroupChatGovernor.class);
    private static final DateTimeFormatter HOUR_LABEL = DateTimeFormatter.ofPattern("HH:00");
    /** 授权令牌有效期：一轮回复从提示到发送通常几秒~几十秒；过期即作废 */
    private static final long INVITE_TOKEN_TTL_MS = 180_000L;

    public record Decision(boolean allowed, String reason) {
        public static Decision allow() {
            return new Decision(true, "ok");
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason);
        }
    }

    /** 给提示词用的额度状态：本小时随机额度多少、已用多少、还剩多少、离下一个整点还有几分钟 */
    public record QuotaStatus(int quota, int used, int remaining, int minutesLeft, String hourLabel) {
        public String describe() {
            return hourLabel + " 这小时：" + used + "/" + quota + " 条已用，还剩 " + remaining
                    + " 条，距下一个整点还有 " + minutesLeft + " 分钟";
        }
    }

    private static final class State {
        long lastHumanAt;
        long lastReplyAt;
        long lastBotReplyAt;
        long lastSisterInviteAt;
        String hourKey;
        int hourQuota;
        int hourUsed;
    }

    private final AgentSettingsService settings;
    private final Random random;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    /** 本轮的"叫姐姐授权"：只有被授权的轮次，笨鱼写 @姐姐 才会真的转成提及 */
    private final Map<String, Long> inviteTokens = new ConcurrentHashMap<>();

    /** Spring 用这个构造器注入；另一个包内构造器只给测试用（固定种子）——必须标 @Autowired，否则 Spring 看到两个构造器会报 No default constructor */
    @org.springframework.beans.factory.annotation.Autowired
    public GroupChatGovernor(AgentSettingsService settings) {
        this(settings, ThreadLocalRandom.current());
    }

    /** 测试用：可注入固定种子的 Random 控制额度随机值 */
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
     * 要不要回这条**人类**消息。普通消息受冷却 + 每小时额度约束；被 @/点名直接放行（仍计入已用）。
     */
    public synchronized Decision tryAcquireHumanReply(String conversationId, boolean explicitlyMentioned) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        if (explicitlyMentioned) {
            state.hourUsed++;
            state.lastReplyAt = now;
            return Decision.allow();
        }
        int cooldown = settings == null ? 0 : settings.groupReplyCooldownSeconds();
        if (cooldown > 0 && state.lastReplyAt > 0 && now - state.lastReplyAt < cooldown * 1000L) {
            long waitSeconds = (cooldown * 1000L - (now - state.lastReplyAt) + 999L) / 1000L;
            return Decision.deny("离上次回复还差 " + waitSeconds + " 秒（间隔 " + cooldown + " 秒）");
        }
        if (state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时额度用完了（" + state.hourUsed + "/" + state.hourQuota
                    + "），等下一个整点；@ 仍会回");
        }
        state.hourUsed++;
        state.lastReplyAt = now;
        return Decision.allow();
    }

    /**
     * 要不要回这条**机器人**消息；允许时当场记账。
     */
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
            return Decision.deny("本小时额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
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
        state.lastReplyAt = now;
        state.hourUsed++;
        log.info("[群聊闸门] 允许回机器人 conv={} mentioned={} 本小时={}/{}",
                conversationId, explicitlyAddressed, state.hourUsed, state.hourQuota);
        return Decision.allow();
    }

    /**
     * 授权本轮可以叫姐姐（提示词会据此提示笨鱼写 @姐姐）。真正发出去时由
     * {@link #tryAcquireSisterInvite(String)} 消费令牌；没被授权/冷却/额度不足时本地化会把 @姐姐 降级成纯文字。
     *
     * @param force true = 机主明确提到/叫姐姐（额度与随机都不拦，仍受冷却与在线窗口约束）
     */
    public synchronized Decision grantSisterInvite(String conversationId, boolean force) {
        if (conversationId == null || conversationId.isBlank() || settings == null) {
            return Decision.allow();
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        int humanWindow = settings.groupBotChatHumanWindowMinutes();
        if (humanWindow > 0 && (state.lastHumanAt <= 0 || now - state.lastHumanAt > humanWindow * 60_000L)) {
            return Decision.deny("机主不在线（超过 " + humanWindow + " 分钟没说话）");
        }
        int cooldown = settings.sisterInviteCooldownSeconds();
        if (cooldown > 0 && state.lastSisterInviteAt > 0 && now - state.lastSisterInviteAt < cooldown * 1000L) {
            long waitSeconds = (cooldown * 1000L - (now - state.lastSisterInviteAt) + 999L) / 1000L;
            return Decision.deny("离上次叫姐姐还差 " + waitSeconds + " 秒（冷却 " + cooldown + " 秒）");
        }
        if (!force && state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
        }
        state.lastSisterInviteAt = now;
        state.hourUsed++; // 预留一条给姐姐的回复
        inviteTokens.put(conversationId, now + INVITE_TOKEN_TTL_MS);
        return Decision.allow();
    }

    /** 发送时消费"叫姐姐"授权；没有令牌就降级（不触发姐姐） */
    public synchronized Decision tryAcquireSisterInvite(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        Long expiry = inviteTokens.remove(conversationId);
        if (expiry == null) {
            return Decision.deny("这轮没有叫姐姐的授权（随机没抽中 / 机主没叫 / 冷却中）");
        }
        if (System.currentTimeMillis() > expiry) {
            return Decision.deny("叫姐姐的授权已过期");
        }
        return Decision.allow();
    }

    public synchronized void clearInviteToken(String conversationId) {
        if (conversationId != null) {
            inviteTokens.remove(conversationId);
        }
    }

    /** 私聊后到群里冒泡：消耗 1 条当小时额度（不要求机主最近在群里说话——他正在私聊就是在线） */
    public synchronized Decision tryAcquireChime(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        long now = System.currentTimeMillis();
        State state = state(conversationId, now);
        if (state.hourUsed >= state.hourQuota) {
            return Decision.deny("本小时额度用完了（" + state.hourUsed + "/" + state.hourQuota + "）");
        }
        state.hourUsed++;
        return Decision.allow();
    }

    /** 给提示词用：当前整点小时的随机额度状态 */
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
            inviteTokens.remove(conversationId);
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
            log.info("[群聊闸门] 新整点小时 {} 随机额度={} conv={}", key, state.hourQuota, conversationId);
        }
        return state;
    }
}

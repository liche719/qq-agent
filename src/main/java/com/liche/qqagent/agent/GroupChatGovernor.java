package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 群聊节奏闸门（2026-12-15 重做）：不靠"你 @ 谁"来开关，而是按**在线状态 + 说话频率**动态调节。
 *
 * <p>三个维度：
 * <ul>
 *   <li><b>你在线吗</b>：机主最近 {@code groupBotChatHumanWindowMinutes} 分钟在群里说过话（或私聊过笨鱼）才算在线；
 *       离线超窗后机器人之间自动静默。</li>
 *   <li><b>你说得快不快</b>：笨鱼两次接话至少隔 {@code groupReplyCooldownSeconds} 秒（被点名可突破），
 *       每分钟最多回 {@code groupMaxRepliesPerMinute} 条；你刷屏时它只回其中一部分，不会逐条秒回。</li>
 *   <li><b>她们会不会聊起来没完</b>：回姐姐的话要过开关 + 冷却 + 连回上限 + 每日上限 + 未点名概率；
 *       叫姐姐（@姐姐 把话递给她）也要过 {@code sisterInviteCooldownSeconds} 冷却与在线窗口，直接决定姐姐出现频率。</li>
 * </ul>
 * 状态放内存：单实例足够；重启后"没有最近的人类消息"→ 默认静默，直到机主再次说话。
 */
@Component
public class GroupChatGovernor {

    private static final Logger log = LoggerFactory.getLogger(GroupChatGovernor.class);

    public record Decision(boolean allowed, String reason) {
        public static Decision allow() {
            return new Decision(true, "ok");
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason);
        }
    }

    private static final class State {
        long lastHumanAt;
        long lastReplyAt;
        long lastBotReplyAt;
        long lastSisterInviteAt;
        int botRepliesSinceHuman;
        LocalDate day;
        int dailyCount;
        final Deque<Long> replyTimes = new ArrayDeque<>();
    }

    private final AgentSettingsService settings;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    public GroupChatGovernor(AgentSettingsService settings) {
        this.settings = settings;
    }

    /** 人类在群里发了言：刷新活跃时间，并把"连续回机器人"计数归零 */
    public synchronized void recordHumanMessage(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        State state = states.computeIfAbsent(conversationId, key -> new State());
        state.lastHumanAt = System.currentTimeMillis();
        state.botRepliesSinceHuman = 0;
    }

    /** 私聊里机主说话也算"在线"（让群里姐妹知道你还在用 QQ） */
    public synchronized void recordOwnerActivity(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        states.computeIfAbsent(conversationId, key -> new State()).lastHumanAt = System.currentTimeMillis();
    }

    /**
     * 要不要回这条**人类**消息。普通消息受冷却 + 每分钟上限约束；被 @/点名则直接放行（但仍计入统计）。
     */
    public synchronized Decision tryAcquireHumanReply(String conversationId, boolean explicitlyMentioned) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        long now = System.currentTimeMillis();
        State state = states.computeIfAbsent(conversationId, key -> new State());
        pruneReplyTimes(state, now);
        if (explicitlyMentioned) {
            recordReply(state, now);
            return Decision.allow();
        }
        int cooldown = settings == null ? 0 : settings.groupReplyCooldownSeconds();
        if (cooldown > 0 && state.lastReplyAt > 0 && now - state.lastReplyAt < cooldown * 1000L) {
            long waitSeconds = (cooldown * 1000L - (now - state.lastReplyAt) + 999L) / 1000L;
            return Decision.deny("离上次回复还差 " + waitSeconds + " 秒（冷却 " + cooldown + " 秒）");
        }
        int maxPerMinute = settings == null ? 0 : settings.groupMaxRepliesPerMinute();
        if (maxPerMinute > 0 && state.replyTimes.size() >= maxPerMinute) {
            return Decision.deny("这一分钟已经回了 " + state.replyTimes.size() + " 条（上限 " + maxPerMinute + "）");
        }
        recordReply(state, now);
        return Decision.allow();
    }

    /**
     * 要不要回这条**机器人**消息；允许时当场记账。
     *
     * @param explicitlyAddressed 这条机器人消息是否 @/点名了笨鱼
     */
    public synchronized Decision tryAcquireBotReply(String conversationId, boolean explicitlyAddressed) {
        if (conversationId == null || conversationId.isBlank()) {
            return Decision.deny("缺会话");
        }
        if (settings == null || !settings.groupReplyBots()) {
            return Decision.deny("未开启接机器人消息（groupReplyBots=false）");
        }
        long now = System.currentTimeMillis();
        State state = states.computeIfAbsent(conversationId, key -> new State());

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
        pruneReplyTimes(state, now);
        int maxPerMinute = settings.groupMaxRepliesPerMinute();
        if (maxPerMinute > 0 && state.replyTimes.size() >= maxPerMinute) {
            return Decision.deny("这一分钟已经回了 " + state.replyTimes.size() + " 条（上限 " + maxPerMinute + "）");
        }
        int cooldownSeconds = settings.groupBotChatCooldownSeconds();
        if (cooldownSeconds > 0 && state.lastBotReplyAt > 0
                && now - state.lastBotReplyAt < cooldownSeconds * 1000L) {
            return Decision.deny("离上次回机器人还不到 " + cooldownSeconds + " 秒");
        }
        int maxChain = settings.groupBotChatMaxChain();
        if (state.botRepliesSinceHuman >= maxChain) {
            return Decision.deny("机主上次说话后机器人已经连续回了 " + state.botRepliesSinceHuman
                    + " 次（上限 " + maxChain + "）");
        }
        LocalDate today = LocalDate.now();
        if (state.day == null || !today.equals(state.day)) {
            state.day = today;
            state.dailyCount = 0;
        }
        int dailyLimit = settings.groupBotChatDailyLimit();
        if (dailyLimit > 0 && state.dailyCount >= dailyLimit) {
            return Decision.deny("今天机器人互聊已到上限 " + dailyLimit + " 次");
        }
        if (!explicitlyAddressed) {
            int chance = settings.groupBotChatChancePercent();
            if (chance <= 0) {
                return Decision.deny("没被点名，不接话（概率 0%）");
            }
            if (ThreadLocalRandom.current().nextInt(100) >= chance) {
                return Decision.deny("没被点名，这次随机没命中（" + chance + "%）");
            }
        }
        state.lastBotReplyAt = now;
        state.botRepliesSinceHuman++;
        state.dailyCount++;
        recordReply(state, now);
        log.info("[群聊闸门] 允许回机器人 conv={} mentioned={} 连回={}/{} 今日={}/{}",
                conversationId, explicitlyAddressed, state.botRepliesSinceHuman, maxChain,
                state.dailyCount, dailyLimit <= 0 ? "∞" : String.valueOf(dailyLimit));
        return Decision.allow();
    }

    /**
     * 能不能在回复里用 @姐姐 真正叫到她（invite）。一次回复最多叫一次；冷却/离线时会把 @姐姐 降级成纯文字「姐姐」。
     */
    public synchronized Decision tryAcquireSisterInvite(String conversationId) {
        if (conversationId == null || conversationId.isBlank() || settings == null) {
            return Decision.allow();
        }
        long now = System.currentTimeMillis();
        State state = states.computeIfAbsent(conversationId, key -> new State());
        int humanWindow = settings.groupBotChatHumanWindowMinutes();
        if (humanWindow > 0 && (state.lastHumanAt <= 0 || now - state.lastHumanAt > humanWindow * 60_000L)) {
            return Decision.deny("机主不在线（超过 " + humanWindow + " 分钟没说话），先不叫姐姐");
        }
        int cooldown = settings.sisterInviteCooldownSeconds();
        if (cooldown > 0 && state.lastSisterInviteAt > 0 && now - state.lastSisterInviteAt < cooldown * 1000L) {
            long waitSeconds = (cooldown * 1000L - (now - state.lastSisterInviteAt) + 999L) / 1000L;
            return Decision.deny("离上次叫姐姐还差 " + waitSeconds + " 秒（冷却 " + cooldown + " 秒）");
        }
        state.lastSisterInviteAt = now;
        return Decision.allow();
    }

    /** 测试/诊断用：当前会话在机主上次说话之后回了几次机器人 */
    public synchronized int botRepliesSinceHuman(String conversationId) {
        State state = states.get(conversationId);
        return state == null ? 0 : state.botRepliesSinceHuman;
    }

    public synchronized void reset(String conversationId) {
        if (conversationId != null) {
            states.remove(conversationId);
        }
    }

    private static void recordReply(State state, long now) {
        state.lastReplyAt = now;
        state.replyTimes.addLast(now);
    }

    private static void pruneReplyTimes(State state, long now) {
        while (!state.replyTimes.isEmpty() && now - state.replyTimes.peekFirst() > 60_000L) {
            state.replyTimes.removeFirst();
        }
    }
}

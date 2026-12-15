package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 群聊里「机器人之间偶尔说说话」的闸门（2026-12-15）。
 *
 * <p>为什么需要：两个机器人都在群里时，如果互相回复没有人管，很容易一来一回无限循环，
 * 或者机主一天没上线它们还在聊、白烧 API 额度。这里用的是**不对称的硬闸**：
 * <ul>
 *   <li>首先要是开了 {@code groupReplyBots}；</li>
 *   <li>机主最近 {@code groupBotChatHumanWindowMinutes} 分钟在群里说过话（否则视为离线，自动静默）；</li>
 *   <li>两次回机器人之间至少隔 {@code groupBotChatCooldownSeconds} 秒；</li>
 *   <li>机主最近一条消息之后，最多连续回机器人 {@code groupBotChatMaxChain} 次（机主一说话就重置）；</li>
 *   <li>每天最多 {@code groupBotChatDailyLimit} 次；</li>
 *   <li>没被 @/点名时，还要过 {@code groupBotChatChancePercent}% 的随机命中（"偶尔"）。</li>
 * </ul>
 * 被 @ 的消息也受冷却/连回/每日/活跃窗口约束——免得两个机器人互相 @ 死循环。
 *
 * <p>状态放内存：单实例足够；重启后"没有最近的人类消息"→ 默认静默，直到机主再次说话，这是更安全的一侧。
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
        long lastBotReplyAt;
        int botRepliesSinceHuman;
        LocalDate day;
        int dailyCount;
    }

    private final AgentSettingsService settings;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    public GroupChatGovernor(AgentSettingsService settings) {
        this.settings = settings;
    }

    /** 机主 / 人类在群里发了言：刷新活跃时间，并把"连续回机器人"计数归零 */
    public synchronized void recordHumanMessage(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        State state = states.computeIfAbsent(conversationId, key -> new State());
        state.lastHumanAt = System.currentTimeMillis();
        state.botRepliesSinceHuman = 0;
    }

    /**
     * 要不要回这条机器人消息；允许时**当场记账**（cooldown/连回/每日次数）。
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
        log.info("[群聊闸门] 允许回机器人 conv={} mentioned={} 连回={}/{} 今日={}/{}",
                conversationId, explicitlyAddressed, state.botRepliesSinceHuman, maxChain,
                state.dailyCount, dailyLimit <= 0 ? "∞" : String.valueOf(dailyLimit));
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
}

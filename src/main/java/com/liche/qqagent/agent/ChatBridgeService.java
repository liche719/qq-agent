package com.liche.qqagent.agent;

import com.liche.qqagent.channel.ConversationIds;
import com.liche.qqagent.channel.GroupHistoryStore;
import com.liche.qqagent.channel.qq.QqChannel;
import com.liche.qqagent.config.AgentSettingsService;
import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.memory.ConversationMemoryService;
import com.liche.qqagent.tool.ToolBusinessResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 两边互通（2026-12-16 v7）：小汐以前只能在一边说话/看一边的记录，而知夏可以两边看、两边说。
 *
 * <p>这里给「小汐」补上同样的能力，两个方向都支持（群聊 ⇄ 私聊）：
 * <ul>
 *   <li>{@link #read(String, String, Integer)}：看另一边最近的聊天记录（群聊环形缓冲 / 私聊持久化记忆）；</li>
 *   <li>{@link #send(String, String, String)}：往另一边发一条消息（QQ 主动消息；发完补记到对应会话的记录里）。</li>
 * </ul>
 * 另外编排层每一轮还会自动把另一边的最近几句当背景垫进输入（{@code withCrossSideBackground}），
 * 所以大多数时候不用显式调用 read；需要细看或传话时再用工具。
 *
 * <p>只对"机主的会话"开放：群里只有哥哥和俩机器人（群聊借用机主身份）；别人私聊不能借这个工具看哥哥的私聊/群。
 */
@Component
public class ChatBridgeService {

    private static final Logger log = LoggerFactory.getLogger(ChatBridgeService.class);
    private static final int MAX_SEND_CHARS = 300;
    private static final int LINE_MAX_CHARS = 220;

    private final AlertProperties alertProperties;
    private final AgentSettingsService agentSettingsService;
    private final GroupHistoryStore groupHistoryStore;
    private final ConversationMemoryService conversationMemoryService;
    private final ContextStore contextStore;
    /**
     * 用 ObjectProvider 延迟取 QqChannel：QqChannel → AgentOrchestrator → AgentLoop → ToolRegistry → ChatBridgeTool →
     * 本类 → QqChannel 会成环（Spring Boot 3 默认不允许循环依赖）；运行期再取就断开了。
     */
    private final org.springframework.beans.factory.ObjectProvider<QqChannel> qqChannelProvider;

    public ChatBridgeService(AlertProperties alertProperties,
                             AgentSettingsService agentSettingsService,
                             GroupHistoryStore groupHistoryStore,
                             ConversationMemoryService conversationMemoryService,
                             ContextStore contextStore,
                             org.springframework.beans.factory.ObjectProvider<QqChannel> qqChannelProvider) {
        this.alertProperties = alertProperties;
        this.agentSettingsService = agentSettingsService;
        this.groupHistoryStore = groupHistoryStore;
        this.conversationMemoryService = conversationMemoryService;
        this.contextStore = contextStore;
        this.qqChannelProvider = qqChannelProvider;
    }

    private QqChannel qqChannel() {
        return qqChannelProvider == null ? null : qqChannelProvider.getIfAvailable();
    }

    /** 读另一边最近的聊天记录；side 省略 = 另一边；不认识 side 返回 null。 */
    public ToolBusinessResult read(String currentUserId, String side, Integer limit) {
        if (!allowedUser(currentUserId)) {
            return ToolBusinessResult.failure("两边互通只对哥哥的会话开放。");
        }
        boolean currentGroup = ConversationIds.isQqGroup(currentUserId);
        String target = resolveSide(side, currentGroup);
        if (target == null) {
            return ToolBusinessResult.failure("side 只能是 group（群聊）或 private（私聊）；省略就是另一边。");
        }
        int max = limit == null ? 12 : Math.max(1, Math.min(30, limit));
        if ("group".equals(target)) {
            String conv = groupConversationId();
            if (conv == null || conv.isBlank()) {
                return ToolBusinessResult.failure("现在找不到群会话（群白名单没配、群里也没说过话）。");
            }
            List<GroupHistoryStore.Line> lines = groupHistoryStore.recent(conv, max);
            if (lines == null || lines.isEmpty()) {
                return ToolBusinessResult.success("群里最近没有聊天记录。");
            }
            StringBuilder sb = new StringBuilder("【群里最近 ").append(lines.size()).append(" 条（旧→新）】\n");
            for (GroupHistoryStore.Line line : lines) {
                if (line == null || line.content() == null || line.content().isBlank()) {
                    continue;
                }
                if (SilentReply.isSilent(line.content())) {
                    continue;
                }
                String who = line.bot() ? line.speaker() : "哥哥";
                sb.append(who).append("：").append(clip(line.content())).append('\n');
            }
            return ToolBusinessResult.success(sb.toString().trim());
        }
        String owner = ownerOpenid();
        if (owner == null || owner.isBlank()) {
            return ToolBusinessResult.failure("没配置哥哥的 QQ openid，读不了私聊。");
        }
        List<ContextTurn> turns = conversationMemoryService.recentForContext(owner, max, 2600);
        if (turns == null || turns.isEmpty()) {
            return ToolBusinessResult.success("私聊最近没有聊天记录。");
        }
        StringBuilder sb = new StringBuilder("【私聊最近 ").append(turns.size()).append(" 条（旧→新）】\n");
        int count = 0;
        for (ContextTurn turn : turns) {
            if (turn == null || turn.text() == null || turn.text().isBlank()) {
                continue;
            }
            if (SilentReply.isSilent(turn.text())) {
                continue;
            }
            String role = turn.role() == null ? "" : turn.role().toLowerCase();
            String who = "assistant".equals(role) ? "小汐" : "user".equals(role) ? "哥哥" : null;
            if (who == null) {
                continue;
            }
            sb.append(who).append("：").append(clip(turn.text())).append('\n');
            count++;
        }
        if (count == 0) {
            return ToolBusinessResult.success("私聊最近没有聊天记录。");
        }
        return ToolBusinessResult.success(sb.toString().trim());
    }

    /** 往另一边发一条消息；side 必填（group/private）。 */
    public ToolBusinessResult send(String currentUserId, String side, String text) {
        if (!allowedUser(currentUserId)) {
            return ToolBusinessResult.failure("两边互通只对哥哥的会话开放。");
        }
        String content = text == null ? "" : text.strip();
        if (content.isEmpty()) {
            return ToolBusinessResult.failure("要发什么？先写一句再发。");
        }
        if (content.length() > MAX_SEND_CHARS) {
            return ToolBusinessResult.failure("太长了（最多 " + MAX_SEND_CHARS + " 字）；挑一两句发，剩下的留着当面说。");
        }
        boolean currentGroup = ConversationIds.isQqGroup(currentUserId);
        String target = resolveSide(side, currentGroup);
        if (target == null) {
            return ToolBusinessResult.failure("side 必填：group（发到群里）或 private（发到私聊）。");
        }
        if ("group".equals(target)) {
            String conv = groupConversationId();
            if (conv == null || conv.isBlank()) {
                return ToolBusinessResult.failure("现在找不到群会话（群白名单没配、群里也没说过话）。");
            }
            boolean sent = qqChannel() != null && qqChannel().sendBridgeMessage(conv, content);
            if (!sent) {
                return ToolBusinessResult.failure("没发出去：QQ 接口没确认成功（稍后再试，别重复连发）。");
            }
            return ToolBusinessResult.success("已经发到群里：「" + clip(content) + "」。发完别在私聊里再复述一遍整段；等他们回就好。");
        }
        String owner = ownerOpenid();
        if (owner == null || owner.isBlank()) {
            return ToolBusinessResult.failure("没配置哥哥的 QQ openid，发不了私聊。");
        }
        boolean sent = qqChannel() != null && qqChannel().sendBridgeMessage(owner, content);
        if (!sent) {
            return ToolBusinessResult.failure("没发出去：QQ 接口没确认成功（稍后再试，别重复连发）。");
        }
        // 发到私聊 = 私聊里多了一条"小汐说"的记录：写进短期上下文 + 持久化，下一轮/以后都看得到
        try {
            String eventKey = "bridge-" + System.nanoTime();
            contextStore.push(owner, "assistant", content, List.of());
            conversationMemoryService.record(owner, "assistant", eventKey, content, List.of(), null);
        } catch (RuntimeException exception) {
            log.warn("bridge 私聊消息已发出但补记记录失败：{}", exception.getMessage());
        }
        log.info("[bridge] sent to private owner={} text={}", owner, clip(content));
        return ToolBusinessResult.success("已经私聊发给哥哥了：「" + clip(content) + "」。发完别在群里再复述一遍整段；等他回就好。");
    }

    private boolean allowedUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        if (ConversationIds.isQqGroup(userId)) {
            return true;
        }
        return groupIdentityResolverIsOwner(userId);
    }

    private boolean groupIdentityResolverIsOwner(String userId) {
        String owner = ownerOpenid();
        return owner != null && owner.equals(userId.trim());
    }

    private String ownerOpenid() {
        String owner = alertProperties == null ? null : alertProperties.getQqOpenid();
        return owner == null ? null : owner.trim();
    }

    /** side 省略 = 另一边；返回 "group"/"private"；不认识返回 null */
    private String resolveSide(String side, boolean currentGroup) {
        String raw = side == null ? "" : side.trim().toLowerCase();
        if (raw.isEmpty()) {
            return currentGroup ? "private" : "group";
        }
        if (raw.contains("group") || raw.contains("群")) {
            return "group";
        }
        if (raw.contains("private") || raw.contains("私") || raw.contains("c2c") || raw.contains("dm")) {
            return "private";
        }
        return null;
    }

    private String groupConversationId() {
        if (agentSettingsService != null) {
            Set<String> allowed = agentSettingsService.allowedGroupOpenids();
            if (allowed != null && !allowed.isEmpty()) {
                return ConversationIds.qqGroup(allowed.iterator().next());
            }
        }
        QqChannel channel = qqChannel();
        return channel == null ? null : channel.targetGroupConversationId();
    }

    private static String clip(String text) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= LINE_MAX_CHARS ? flat : flat.substring(0, LINE_MAX_CHARS - 1) + "…";
    }
}

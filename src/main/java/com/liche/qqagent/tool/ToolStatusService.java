package com.liche.qqagent.tool;

import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.channel.OutboundMedia;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 工具状态推送：工具调用前后主动向用户推送状态消息（如「我正在搜索相关资料…」）。
 * 当前用户/bot/通道由 Agent 编排器在处理消息线程上绑定（ThreadLocal）。
 */
@Component
public class ToolStatusService {

    private static final Logger log = LoggerFactory.getLogger(ToolStatusService.class);

    private static final class StatusContext {
        private final String userId;
        private final String replyToMsgId;
        private String botId;
        private String channel;
        private int depth = 1;
        private boolean sent;

        private StatusContext(String userId, String replyToMsgId, String botId, String channel) {
            this.userId = userId;
            this.replyToMsgId = replyToMsgId;
            this.botId = botId;
            this.channel = channel;
        }
    }

    private final List<ChatChannel> channels;
    private final boolean progressEnabled;
    /** 运行时设置（2026-12-15）：面板改了「显示工具调用进度」立刻生效；用 setter 注入避免构造器变动 */
    private com.liche.qqagent.config.AgentSettingsService agentSettingsService;

    @Autowired(required = false)
    public void setAgentSettingsService(com.liche.qqagent.config.AgentSettingsService agentSettingsService) {
        this.agentSettingsService = agentSettingsService;
    }

    private boolean effectiveProgressEnabled() {
        return agentSettingsService != null ? agentSettingsService.toolProgressEnabled() : progressEnabled;
    }

    private final ThreadLocal<StatusContext> current = new ThreadLocal<>();

    @Autowired
    public ToolStatusService(List<ChatChannel> channels,
                             @Value("${agent.tool-progress-enabled:false}") boolean progressEnabled) {
        this.channels = channels;
        this.progressEnabled = progressEnabled;
    }

    public ToolStatusService(List<ChatChannel> channels) {
        this(channels, true);
    }

    public void bind(String userId, String replyToMsgId, String botId, String channel) {
        StatusContext existing = current.get();
        if (existing != null && existing.userId.equals(userId)) {
            existing.depth++;
            existing.botId = botId;
            existing.channel = channel;
            return;
        }
        current.set(new StatusContext(userId, replyToMsgId, botId, channel));
    }

    public void unbind() {
        StatusContext context = current.get();
        if (context == null || --context.depth <= 0) {
            current.remove();
        }
    }

    public String currentUserId() {
        StatusContext context = current.get();
        return context == null ? null : context.userId;
    }

    /** 当前上下文的 botId（2026-10-29：把上下文带到别的线程时要快照它） */
    public String currentBotId() {
        StatusContext context = current.get();
        return context == null ? null : context.botId;
    }

    /** 当前上下文的 channel */
    public String currentChannel() {
        StatusContext context = current.get();
        return context == null ? null : context.channel;
    }

    /** 当前上下文的 replyToMsgId */
    public String currentReplyToMsgId() {
        StatusContext context = current.get();
        return context == null ? null : context.replyToMsgId;
    }

    /**
     * 取当前用户，取不到就抛（2026-10-28 去重：原来 9 个工具类各写了一份同样实现）。
     *
     * <p>工具只能在这个上下文里跑；没有上下文说明调用链有问题（比如从调度器直接调了工具），
     * 所以是异常而不是返回 null——早点炸比静默写错数据好。
     */
    public String requireCurrentUserId() {
        String userId = currentUserId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalStateException("当前用户上下文不可用，无法执行该操作。");
        }
        return userId;
    }

    public void push(String text) {
        StatusContext context = current.get();
        if (!effectiveProgressEnabled() || context == null || context.sent || channels.isEmpty()) {
            return;
        }
        ChatChannel c = channelFor(context.channel);
        if (c != null) {
            c.sendTextReplyFrom(context.botId, context.userId, context.replyToMsgId, text);
            context.sent = true;
        }
    }

    /**
     * 发一条"我在忙"的提示：**不受 progressEnabled 开关限制**（那是给逐条工具进度用的），
     * 但仍然每轮只发一条（{@code context.sent} 置位后不再重复）。用于升档这种长等待场景。
     */
    public boolean pushNotice(String text) {
        StatusContext context = current.get();
        if (context == null || context.sent || text == null || text.isBlank() || channels.isEmpty()) {
            return false;
        }
        ChatChannel channel = channelFor(context.channel);
        if (channel == null) {
            return false;
        }
        channel.sendTextReplyFrom(context.botId, context.userId, context.replyToMsgId, text);
        context.sent = true;
        log.info("已发送一次中途提示 user={} text={}", context.userId, text);
        return true;
    }

    public boolean sendMedia(OutboundMedia media) {
        StatusContext context = current.get();
        if (context == null || media == null) {
            return false;
        }
        ChatChannel channel = channelFor(context.channel);
        return channel != null && channel.sendMediaReplyFrom(context.botId, context.userId,
                context.replyToMsgId, media);
    }

    /** 发语音：参数是音频地址（QQ 自己去下载），通道不支持时返回 false */
    public boolean sendVoice(String audioUrl) {
        StatusContext context = current.get();
        if (context == null) {
            // 定时/后台这类独立线程里的调用，没绑上下文就会静默 false（2026-10-22 卡在这）
            log.info("语音未发送：没有工具上下文");
            return false;
        }
        if (audioUrl == null || audioUrl.isBlank()) {
            return false;
        }
        ChatChannel channel = channelFor(context.channel);
        if (channel == null) {
            log.info("语音未发送：找不到通道 channel={}", context.channel);
            return false;
        }
        boolean sent = channel.sendVoiceReplyFrom(context.botId, context.userId,
                context.replyToMsgId, audioUrl);
        if (!sent) {
            log.info("语音未发送：通道返回失败 channel={} user={} replyTo={}",
                    context.channel, context.userId, context.replyToMsgId);
        }
        return sent;
    }

    private ChatChannel channelFor(String channelName) {
        if (channelName == null || channelName.isBlank()) {
            return null;
        }
        for (ChatChannel c : channels) {
            if (channelName.equals(c.channel())) {
                return c;
            }
        }
        return null;
    }
}

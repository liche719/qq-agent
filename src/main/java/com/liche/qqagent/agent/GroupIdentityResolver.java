package com.liche.qqagent.agent;

import com.liche.qqagent.channel.ConversationIds;
import com.liche.qqagent.config.AlertProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 「这个会话里该用谁的身份」解析（2026-12-15，群聊用）。
 *
 * <p>私聊：会话 id 就是对方 openid，身份就是它自己。
 *
 * <p>QQ 群聊：会话 id 是 {@code qq-group:<group_openid>}——它是**回复目标和会话历史**的键，
 * 但只用它当身份的话，笨鱼在群里会变成一个没设置人设、什么记忆都没有的新用户。
 * 所以默认（{@code qq.group-as-owner=true}）群里**借用机主身份**（{@link AlertProperties#getQqOpenid()}）：
 * 人设、记忆、工具都还是机主那一份；会话历史与回复目标仍按群会话隔离。
 *
 * <p>隐私边界：这等于把机主记忆带进群聊——只适合"机主 + 自己的机器人"这种群。
 * 群里加入其他人时请关闭 {@code QQ_GROUP_AS_OWNER=false}（群会退化成独立租户：默认人设、空记忆）。
 */
@Component
public class GroupIdentityResolver {

    private final AlertProperties alertProperties;
    private final boolean borrowOwner;

    /** 运行时设置（2026-12-15）：面板改了「群聊沿用主人设与记忆」立刻生效；用 setter 注入，别动构造器 */
    private com.liche.qqagent.config.AgentSettingsService agentSettingsService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentSettingsService(com.liche.qqagent.config.AgentSettingsService agentSettingsService) {
        this.agentSettingsService = agentSettingsService;
    }

    public GroupIdentityResolver(AlertProperties alertProperties,
                                 @Value("${qq.group-as-owner:true}") boolean borrowOwner) {
        this.alertProperties = alertProperties;
        this.borrowOwner = borrowOwner;
    }

    /** 这个身份是不是机主本人（设置里的全局人设只对机主/群聊借用机主生效） */
    public boolean isOwner(String userId) {
        String owner = alertProperties == null ? null : alertProperties.getQqOpenid();
        return owner != null && !owner.isBlank() && owner.trim().equals(userId);
    }

    /** 会话 id → 本次对话该用的身份 id（人设 / 记忆 / 工具） */
    public String identityFor(String conversationId) {
        boolean enabled = agentSettingsService != null ? agentSettingsService.groupAsOwner() : borrowOwner;
        if (!enabled || !ConversationIds.isQqGroup(conversationId)) {
            return conversationId;
        }
        String owner = alertProperties == null ? null : alertProperties.getQqOpenid();
        return owner == null || owner.isBlank() ? conversationId : owner.trim();
    }
}

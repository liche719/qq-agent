package com.liche.qqagent.command.handler;

import com.liche.qqagent.command.CommandHandler;
import com.liche.qqagent.exception.BizException;
import com.liche.qqagent.user.UserService;
import org.springframework.stereotype.Component;

/** /set-prompt 内容：更新当前用户的专属人设提示词 */
@Component
public class SetPromptHandler implements CommandHandler {

    private final UserService userService;

    /** 2026-12-15：私聊提示词与人设合并后，机主改人设要同步到设置项（面板看到同一份）；用字段注入避免动构造器 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.liche.qqagent.config.AgentSettingsService agentSettingsService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.liche.qqagent.agent.GroupIdentityResolver groupIdentityResolver;

    public SetPromptHandler(UserService userService) {
        this.userService = userService;
    }

    private void syncOwnerPersona(String userId, String args) {
        if (agentSettingsService == null || groupIdentityResolver == null
                || !groupIdentityResolver.isOwner(userId)) {
            return;
        }
        try {
            agentSettingsService.update(java.util.Map.of("persona", args));
        } catch (RuntimeException exception) {
            org.slf4j.LoggerFactory.getLogger(SetPromptHandler.class)
                    .warn("同步机主人设到设置项失败：{}", exception.getMessage());
        }
    }

    @Override
    public String name() {
        return "set-prompt";
    }

    @Override
    public String description() {
        return "更新你的专属人设，例如：/set-prompt 你是我的健身教练";
    }

    @Override
    public String handle(String args, String userId) {
        if (args.isBlank()) {
            return "请提供新的身份设定，例如：/set-prompt 你是我的健身教练，说话直接一点。";
        }
        try {
            userService.updatePersona(userId, args);
            syncOwnerPersona(userId, args);
            String preview = args.length() > 50 ? args.substring(0, 50) + "…" : args;
            return "好，人设已更新为：「" + preview + "」。从现在起我就按这个人设陪你。";
        } catch (BizException e) {
            return e.getMessage();
        }
    }
}

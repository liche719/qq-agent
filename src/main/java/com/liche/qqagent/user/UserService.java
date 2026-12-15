package com.liche.qqagent.user;

import com.liche.qqagent.exception.BizException;
import com.liche.qqagent.config.AgentPolicyProperties;
import com.liche.qqagent.log.UserLogService;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;

/** 用户档案服务：新用户首次对话自动写入默认基础人设 */
@Service
public class UserService {

    public static final String DEFAULT_PERSONA = AgentPolicyProperties.DEFAULT_PERSONA;

    private final UserProfileRepository userProfileRepository;
    private final UserLogService userLogService;
    private final String defaultPersona;
    private final int maxPersonaChars;

    @org.springframework.beans.factory.annotation.Autowired
    public UserService(UserProfileRepository userProfileRepository,
                       UserLogService userLogService,
                       AgentPolicyProperties policyProperties) {
        this.userProfileRepository = userProfileRepository;
        this.userLogService = userLogService;
        AgentPolicyProperties policies = policyProperties == null ? new AgentPolicyProperties() : policyProperties;
        this.defaultPersona = policies.getDefaultPersona() == null || policies.getDefaultPersona().isBlank()
                ? DEFAULT_PERSONA : policies.getDefaultPersona().trim();
        int configuredMax = policies.getMaxPersonaChars();
        this.maxPersonaChars = configuredMax < 128 || configuredMax > 10_000 ? 2_000 : configuredMax;
    }

    public UserService(UserProfileRepository userProfileRepository, UserLogService userLogService) {
        this(userProfileRepository, userLogService, new AgentPolicyProperties());
    }

    public UserProfile getOrCreate(String userId) {
        return userProfileRepository.findById(userId)
                .orElseGet(() -> userProfileRepository.save(new UserProfile(userId, defaultPersona)));
    }

    public UserProfile get(String userId) {
        return userProfileRepository.findById(userId)
                .orElseThrow(() -> new BizException("用户不存在: " + userId));
    }

    /** /set-prompt：更新当前用户专属人设（写操作日志留痕） */
    public void updatePersona(String userId, String newPersona) {
        if (newPersona == null || newPersona.isBlank()) {
            throw new BizException("人设内容不能为空");
        }
        if (newPersona.length() > maxPersonaChars) {
            throw new BizException("人设内容太长了，控制在 " + maxPersonaChars + " 字以内吧");
        }
        UserProfile profile = get(userId);
        profile.setPersona(newPersona.trim());
        profile.setUpdatedAt(java.time.LocalDateTime.now());
        userProfileRepository.save(profile);
        userLogService.record(userId, "SET_PROMPT", Map.of("personaLength", newPersona.trim().length()));
    }

    public boolean isMemoryEnabled(String userId) {
        return !Boolean.FALSE.equals(get(userId).getMemoryEnabled());
    }

    public void setMemoryEnabled(String userId, boolean enabled) {
        UserProfile profile = get(userId);
        profile.setMemoryEnabled(enabled);
        profile.setUpdatedAt(java.time.LocalDateTime.now());
        userProfileRepository.save(profile);
        userLogService.record(userId, enabled ? "MEMORY_ENABLED" : "MEMORY_DISABLED");
    }

    public void touchDelivery(String userId, String botId, String channel) {
        LocalDateTime now = LocalDateTime.now();
        // 定向 UPDATE，理由见 UserProfileRepository.touchDelivery 的注释：
        // 整行 save 会顺带回写旧快照，把并发写入的字段抹掉
        if (userProfileRepository.touchDelivery(userId, botId, channel, now) == 0) {
            // 这个用户的行还不存在（第一次见到）：走一次创建
            UserProfile profile = getOrCreate(userId);
            profile.setLastBotId(botId);
            profile.setLastChannel(channel);
            profile.setLastSeenAt(now);
            profile.setUpdatedAt(now);
            userProfileRepository.save(profile);
        }
    }

    public UserProfile configureProactiveCare(String userId, boolean enabled, String cadence,
                                              LocalDateTime nextCareAt) {
        UserProfile profile = get(userId);
        profile.setProactiveCareEnabled(enabled);
        if (cadence != null) profile.setProactiveCareCadence(cadence);
        profile.setNextCareAt(enabled ? nextCareAt : null);
        profile.setUpdatedAt(LocalDateTime.now());
        userProfileRepository.save(profile);
        userLogService.record(userId, enabled ? "PROACTIVE_CARE_ENABLED" : "PROACTIVE_CARE_DISABLED",
                Map.of("enabled", enabled));
        return profile;
    }
}

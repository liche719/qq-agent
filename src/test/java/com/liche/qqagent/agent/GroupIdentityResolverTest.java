package com.liche.qqagent.agent;

import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 群聊身份解析（2026-12-15）：群里借机主身份，私聊原样。 */
class GroupIdentityResolverTest {

    private static AlertProperties alerts(String openid) {
        AlertProperties properties = new AlertProperties();
        properties.setQqOpenid(openid);
        return properties;
    }

    @Test
    void privateChatKeepsItsOwnIdentity() {
        GroupIdentityResolver resolver = new GroupIdentityResolver(alerts("owner-1"), true);
        assertEquals("user-1", resolver.identityFor("user-1"));
    }

    @Test
    void groupBorrowsOwnerIdentityByDefault() {
        GroupIdentityResolver resolver = new GroupIdentityResolver(alerts("owner-1"), true);
        assertEquals("owner-1", resolver.identityFor("qq-group:group-openid"));
    }

    @Test
    void groupCanBeDisabledOrOwnerMissing() {
        assertEquals("qq-group:g", new GroupIdentityResolver(alerts("owner-1"), false)
                .identityFor("qq-group:g"));
        assertEquals("qq-group:g", new GroupIdentityResolver(alerts("  "), true)
                .identityFor("qq-group:g"));
        assertEquals("qq-group:g", new GroupIdentityResolver(alerts(null), true)
                .identityFor("qq-group:g"));
    }

    @Test
    void runtimeSettingCanToggleOwnerBorrowing() {
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.groupAsOwner()).thenReturn(false);
        GroupIdentityResolver resolver = new GroupIdentityResolver(alerts("owner-1"), true);
        resolver.setAgentSettingsService(settings);
        assertEquals("qq-group:g", resolver.identityFor("qq-group:g"));

        when(settings.groupAsOwner()).thenReturn(true);
        assertEquals("owner-1", resolver.identityFor("qq-group:g"));
    }
}

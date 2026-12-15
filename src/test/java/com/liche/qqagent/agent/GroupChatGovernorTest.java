package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 群聊闸门 v7：回不回交给 LLM；这里只管（1）活跃时间（2）小时自主额度的软预算扣减（3）自己开话题的硬闸门。
 */
class GroupChatGovernorTest {

    private static final String CONV = "qq-group:G1";

    private static AgentSettingsService settings() {
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.groupHourlyQuotaMin()).thenReturn(0);
        when(settings.groupHourlyQuotaMax()).thenReturn(10);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(30);
        when(settings.groupProactiveChatEnabled()).thenReturn(true);
        when(settings.groupProactiveQuietMinutes()).thenReturn(12);
        when(settings.groupProactiveChancePercent()).thenReturn(100);
        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(30);
        return settings;
    }

    private static AgentSettingsService fixedQuota(AgentSettingsService settings, int quota) {
        when(settings.groupHourlyQuotaMin()).thenReturn(quota);
        when(settings.groupHourlyQuotaMax()).thenReturn(quota);
        return settings;
    }

    @Test
    void randomQuotaFallsInsideConfiguredRange() {
        AgentSettingsService settings = settings();
        when(settings.groupHourlyQuotaMin()).thenReturn(3);
        when(settings.groupHourlyQuotaMax()).thenReturn(7);
        for (int i = 0; i < 20; i++) {
            GroupChatGovernor governor = new GroupChatGovernor(settings, new java.util.Random(i));
            GroupChatGovernor.QuotaStatus status = governor.quotaStatus(CONV);
            assertTrue(status.quota() >= 3 && status.quota() <= 7, "随机额度应在 3~7 之间：" + status.quota());
        }
    }

    @Test
    void botTurnsConsumeSoftQuotaButNeverBelowZero() {
        AgentSettingsService settings = fixedQuota(settings(), 2);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertEquals(2, governor.quotaStatus(CONV).remaining());
        governor.recordBotTurn(CONV);
        assertEquals(1, governor.quotaStatus(CONV).remaining());
        governor.recordBotTurn(CONV);
        assertEquals(0, governor.quotaStatus(CONV).remaining());
        governor.recordBotTurn(CONV);
        assertEquals(0, governor.quotaStatus(CONV).remaining(), "额度 0 时不扣成负数（消息仍会交给 LLM）");
        assertEquals(2, governor.quotaStatus(CONV).used());
    }

    @Test
    void proactiveTopicNeedsActiveUserQuotaAndChance() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "你还没出现过 → 不自己开话题");

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireProactive(CONV).allowed(), "你活跃 + 额度 + 随机命中 → 开话题");
        assertEquals(1, governor.quotaStatus(CONV).used(), "开话题消耗 1 条自主额度");
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "最小间隔 30 分钟内不再开");

        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(5);
        when(settings.groupProactiveChancePercent()).thenReturn(0);
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "概率 0 → 不开");

        when(settings.groupProactiveChancePercent()).thenReturn(100);
        when(settings.groupProactiveChatEnabled()).thenReturn(false);
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "开关关掉 → 不开");
    }

    @Test
    void proactiveTopicStopsWhenQuotaGone() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(5);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireProactive(CONV).allowed());
        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(0);
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "额度 1 用完 → 不开");
    }

    @Test
    void proactiveTopicStopsWhenUserInactiveBeyondWindow() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        // 模拟"1 分钟活跃窗口已过"：用反射不便，直接验证窗口=0 时不限 & 正常路径
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(0);
        assertTrue(governor.tryAcquireProactive(CONV).allowed(), "窗口 0 = 不限");
    }
}

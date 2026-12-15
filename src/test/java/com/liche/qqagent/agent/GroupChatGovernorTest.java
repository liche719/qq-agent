package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 群聊节奏闸门 v4（2026-12-15）：两个机器人平等、各算各的。
 * 回机主：不占自主额度；@/叫名字必回；普通消息按间隔 + 少量"不想回"随机。
 * 自主发言：每小时随机 0~10 条（回机器人/私聊冒泡），另有 45s 冷却、30min 在线窗口、未点名概率。
 */
class GroupChatGovernorTest {

    private static final String CONV = "qq-group:G1";

    private static AgentSettingsService settings() {
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.groupReplyBots()).thenReturn(true);
        when(settings.groupReplyCooldownSeconds()).thenReturn(0);
        when(settings.groupHourlyQuotaMin()).thenReturn(0);
        when(settings.groupHourlyQuotaMax()).thenReturn(10);
        when(settings.groupBotChatCooldownSeconds()).thenReturn(0);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(30);
        when(settings.groupBotChatChancePercent()).thenReturn(100);
        return settings;
    }

    private static AgentSettingsService fixedQuota(AgentSettingsService settings, int quota) {
        when(settings.groupHourlyQuotaMin()).thenReturn(quota);
        when(settings.groupHourlyQuotaMax()).thenReturn(quota);
        return settings;
    }

    @Test
    void humanMessagesGetRepliedWithoutMentionUntilCooldown() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupReplyCooldownSeconds()).thenReturn(6);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(), "第一句普通聊天要接");
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "冷却内不逐条秒回");
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "被 @ / 叫名字可突破冷却");
    }

    @Test
    void botReplyDoesNotBlockHumanReply() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupReplyCooldownSeconds()).thenReturn(6);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed(), "先回姐姐一句");
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(),
                "回姐姐的话不该吃掉回机主的冷却（机主发消息优先）");
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "回机主自己的 6s 间隔仍生效");
    }

    @Test
    void humanRepliesDoNotConsumeAutonomousQuotaAndIgnoreZeroQuota() {
        AgentSettingsService settings = fixedQuota(settings(), 0);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(), "额度 0 也能回机主");
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "@ 必回，额度 0 也回");
        assertEquals(0, governor.quotaStatus(CONV).used(), "回机主不占自主额度");
        assertEquals(0, governor.quotaStatus(CONV).remaining());
    }

    @Test
    void humanCooldownRemainingIsReportedForDeferredReply() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupReplyCooldownSeconds()).thenReturn(6);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertEquals(0L, governor.humanCooldownRemainingMillis(CONV), "还没回过 → 不用等");
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed());
        long remaining = governor.humanCooldownRemainingMillis(CONV);
        assertTrue(remaining > 0 && remaining <= 6000, "刚回完 → 还剩 0~6 秒：" + remaining);
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "冷却内普通消息先挂起");
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "@/叫名字立即放行");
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
    void deniedWhenBotReplyDisabled() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupReplyBots()).thenReturn(false);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed());
    }

    @Test
    void botChatSilentUntilHumanSpeaksAndWhenWindowZeroUnlimited() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(),
                "机主从没说话时机器人不该自己聊起来");

        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(0);
        GroupChatGovernor unlimited = new GroupChatGovernor(settings);
        assertTrue(unlimited.tryAcquireBotReply(CONV, true).allowed(), "窗口 0 = 不限");
    }

    @Test
    void botCooldownBlocksRapidSecondReply() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupBotChatCooldownSeconds()).thenReturn(60);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "冷却内不能再回机器人");
    }

    @Test
    void botReplyConsumesAutonomousQuotaAndStopsAtZero() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "自主额度 1 用完，不再回姐姐");
        assertEquals(1, governor.quotaStatus(CONV).used());
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(), "额度用完仍照常回机主");
    }

    @Test
    void unmentionedBotMessageNeedsRandomChance() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupBotChatChancePercent()).thenReturn(0);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed(), "被点名时不受概率限制");
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, false).allowed(), "没被点名且概率 0 不接话");
    }

    @Test
    void proactiveTopicNeedsActiveUserQuotaAndChance() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.groupProactiveChatEnabled()).thenReturn(true);
        when(settings.groupProactiveQuietMinutes()).thenReturn(12);
        when(settings.groupProactiveChancePercent()).thenReturn(100);
        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(30);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(30);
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
    void proactiveTopicStopsWhenUserInactiveOrQuotaGone() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        when(settings.groupProactiveChatEnabled()).thenReturn(true);
        when(settings.groupProactiveChancePercent()).thenReturn(100);
        when(settings.groupProactiveMinIntervalMinutes()).thenReturn(5);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(0);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireProactive(CONV).allowed());
        assertFalse(governor.tryAcquireProactive(CONV).allowed(), "额度 1 用完 → 不开");
    }

    @Test
    void privateChimeConsumesAutonomousQuota() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertTrue(governor.tryAcquireAutonomous(CONV).allowed(), "私聊冒泡不要求群里最近有人说话");
        assertFalse(governor.tryAcquireAutonomous(CONV).allowed(), "同一小时自主额度用完就不再冒泡");
        assertEquals(0, governor.quotaStatus(CONV).remaining());
    }
}

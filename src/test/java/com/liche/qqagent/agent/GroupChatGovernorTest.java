package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 群聊节奏闸门 v3（2026-12-15）：每小时随机额度、回复冷却、机器人互聊冷却/在线窗口/概率、
 * 叫姐姐授权与冷却、私聊冒泡额度。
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
        when(settings.sisterInviteCooldownSeconds()).thenReturn(0);
        return settings;
    }

    /** 固定额度：min=max=quota，避免依赖随机数 */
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
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "被 @ 点名可突破冷却");
    }

    @Test
    void hourlyQuotaCapsRepliesAndMentionBypassesIt() {
        AgentSettingsService settings = fixedQuota(settings(), 2);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed());
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "本小时额度 2 条用完");
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "被 @ 不受额度限制");
        GroupChatGovernor.QuotaStatus status = governor.quotaStatus(CONV);
        assertEquals(2, status.quota());
        assertEquals(3, status.used(), "@ 也计入已用");
        assertEquals(0, status.remaining());
        assertTrue(status.minutesLeft() >= 1 && status.minutesLeft() <= 60, "剩余分钟数在 1~60");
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
    void botReplyConsumesSharedHourlyQuota() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "机器人回复也占同一份额度");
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
    void inviteRequiresHumanOnlineAndCooldownAndConsumesTokenOnce() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        when(settings.sisterInviteCooldownSeconds()).thenReturn(60);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        assertFalse(governor.grantSisterInvite(CONV, false).allowed(), "机主不在线不叫姐姐");
        governor.recordHumanMessage(CONV);
        assertTrue(governor.grantSisterInvite(CONV, false).allowed());
        assertTrue(governor.tryAcquireSisterInvite(CONV).allowed(), "授权后第一处 @姐姐 生效");
        assertFalse(governor.tryAcquireSisterInvite(CONV).allowed(), "一次回复只生效一次");
        assertFalse(governor.grantSisterInvite(CONV, true).allowed(), "冷却内机主叫也不重复叫");
    }

    @Test
    void inviteWithoutGrantIsDowngraded() {
        AgentSettingsService settings = fixedQuota(settings(), 10);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireSisterInvite(CONV).allowed(), "没有授权令牌 → @姐姐 降级成纯文字");
    }

    @Test
    void inviteUsesQuotaSlotAndForceCanExceed() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(), "用完唯一额度");
        assertFalse(governor.grantSisterInvite(CONV, false).allowed(), "随机叫姐姐没有额度了");
        assertTrue(governor.grantSisterInvite(CONV, true).allowed(), "机主明确叫姐姐时可以超出额度");
        assertTrue(governor.tryAcquireSisterInvite(CONV).allowed());
        assertEquals(2, governor.quotaStatus(CONV).used(), "叫姐姐预留的那条也计入已用");
    }

    @Test
    void privateChimeConsumesQuota() {
        AgentSettingsService settings = fixedQuota(settings(), 1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertTrue(governor.tryAcquireChime(CONV).allowed(), "私聊冒泡不要求群里最近有人说话");
        assertFalse(governor.tryAcquireChime(CONV).allowed(), "同一小时额度用完就不再冒泡");
        assertEquals(0, governor.quotaStatus(CONV).remaining());
    }
}

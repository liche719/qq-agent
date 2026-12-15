package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 群聊节奏闸门（2026-12-15 重做）：动态回复冷却/每分钟上限、互聊上限、叫姐姐冷却与在线窗口。 */
class GroupChatGovernorTest {

    private static final String CONV = "qq-group:G1";

    private static AgentSettingsService settings() {
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.groupReplyBots()).thenReturn(true);
        when(settings.groupReplyCooldownSeconds()).thenReturn(0);
        when(settings.groupMaxRepliesPerMinute()).thenReturn(0);
        when(settings.groupBotChatCooldownSeconds()).thenReturn(0);
        when(settings.groupBotChatMaxChain()).thenReturn(2);
        when(settings.groupBotChatDailyLimit()).thenReturn(10);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(30);
        when(settings.groupBotChatChancePercent()).thenReturn(100);
        when(settings.sisterInviteCooldownSeconds()).thenReturn(0);
        return settings;
    }

    @Test
    void humanMessagesGetRepliedWithoutMentionUntilCooldown() {
        AgentSettingsService settings = settings();
        when(settings.groupReplyCooldownSeconds()).thenReturn(6);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed(), "第一句普通聊天要接");
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "冷却内不逐条秒回");
        assertTrue(governor.tryAcquireHumanReply(CONV, true).allowed(), "被 @ 点名可突破冷却");
    }

    @Test
    void perMinuteCapLimitsReplies() {
        AgentSettingsService settings = settings();
        when(settings.groupMaxRepliesPerMinute()).thenReturn(2);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed());
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireHumanReply(CONV, false).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "一分钟最多 2 条");
    }

    @Test
    void deniedWhenBotReplyDisabled() {
        AgentSettingsService settings = settings();
        when(settings.groupReplyBots()).thenReturn(false);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed());
    }

    @Test
    void botChatSilentUntilHumanSpeaksAndWhenWindowZeroUnlimited() {
        AgentSettingsService settings = settings();
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(),
                "机主从没说话时机器人不该自己聊起来");

        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(0);
        GroupChatGovernor unlimited = new GroupChatGovernor(settings);
        assertTrue(unlimited.tryAcquireBotReply(CONV, true).allowed(), "窗口 0 = 不限");
    }

    @Test
    void botCooldownBlocksRapidSecondReply() {
        AgentSettingsService settings = settings();
        when(settings.groupBotChatCooldownSeconds()).thenReturn(60);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "冷却内不能再回机器人");
    }

    @Test
    void maxChainStopsLoopUntilHumanSpeaksAgain() {
        AgentSettingsService settings = settings();
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "连回达到 2 次后必须停");
        assertEquals(2, governor.botRepliesSinceHuman(CONV));

        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed(), "机主再次说话后重置连回计数");
    }

    @Test
    void dailyLimitCapsBotChat() {
        AgentSettingsService settings = settings();
        when(settings.groupBotChatDailyLimit()).thenReturn(1);
        when(settings.groupBotChatMaxChain()).thenReturn(10);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "每日上限 1 次");
    }

    @Test
    void unmentionedBotMessageNeedsRandomChance() {
        AgentSettingsService settings = settings();
        when(settings.groupBotChatChancePercent()).thenReturn(0);
        when(settings.groupBotChatMaxChain()).thenReturn(10);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed(), "被点名时不受概率限制");
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, false).allowed(), "没被点名且概率 0 不接话");
    }

    @Test
    void sisterInviteNeedsHumanOnlineAndRespectsCooldown() {
        AgentSettingsService settings = settings();
        when(settings.sisterInviteCooldownSeconds()).thenReturn(60);
        GroupChatGovernor governor = new GroupChatGovernor(settings);

        assertFalse(governor.tryAcquireSisterInvite(CONV).allowed(), "机主不在线不叫姐姐");
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireSisterInvite(CONV).allowed());
        assertFalse(governor.tryAcquireSisterInvite(CONV).allowed(), "冷却内不重复叫姐姐");

        when(settings.sisterInviteCooldownSeconds()).thenReturn(0);
        assertTrue(governor.tryAcquireSisterInvite(CONV).allowed(), "冷却 0 = 不限");
    }

    @Test
    void botReplyCountsTowardPerMinuteCap() {
        AgentSettingsService settings = settings();
        when(settings.groupMaxRepliesPerMinute()).thenReturn(1);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireHumanReply(CONV, false).allowed(), "机器人回复也计入每分钟上限");
    }
}

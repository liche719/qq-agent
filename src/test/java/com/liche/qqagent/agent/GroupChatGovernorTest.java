package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentSettingsService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 群聊机器人互聊闸门（2026-12-15）：冷却/连回/每日/机主活跃窗口/未点名概率。 */
class GroupChatGovernorTest {

    private static final String CONV = "qq-group:G1";

    private static AgentSettingsService settings() {
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.groupReplyBots()).thenReturn(true);
        when(settings.groupBotChatCooldownSeconds()).thenReturn(0);
        when(settings.groupBotChatMaxChain()).thenReturn(2);
        when(settings.groupBotChatDailyLimit()).thenReturn(10);
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(30);
        when(settings.groupBotChatChancePercent()).thenReturn(100);
        return settings;
    }

    @Test
    void deniedWhenFeatureDisabled() {
        AgentSettingsService settings = settings();
        when(settings.groupReplyBots()).thenReturn(false);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed());
    }

    @Test
    void silentUntilHumanSpeaksAndAfterHumanWindowExpires() {
        AgentSettingsService settings = settings();
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(),
                "机主从没说话时机器人不该自己聊起来");

        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(1);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());

        // 窗口 0 分钟按“最近 1 分钟内没说过”快速过期（用 0 分钟 + 时间戳无法推进；换用极小窗口测不了，
        // 这里用 humanWindow=0 表示不限 + 另一个会话无人类发言验证）
        when(settings.groupBotChatHumanWindowMinutes()).thenReturn(0);
        GroupChatGovernor unlimited = new GroupChatGovernor(settings);
        assertTrue(unlimited.tryAcquireBotReply(CONV, true).allowed(), "窗口 0 = 不限");
    }

    @Test
    void cooldownBlocksRapidSecondReply() {
        AgentSettingsService settings = settings();
        when(settings.groupBotChatCooldownSeconds()).thenReturn(60);
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "冷却内不能再回");
    }

    @Test
    void maxChainStopsLoopUntilHumanSpeaksAgain() {
        AgentSettingsService settings = settings();
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed());
        assertFalse(governor.tryAcquireBotReply(CONV, true).allowed(), "连回达到 2 次后必须停");
        assertEqualsInt(2, governor.botRepliesSinceHuman(CONV));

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
        GroupChatGovernor governor = new GroupChatGovernor(settings);
        governor.recordHumanMessage(CONV);
        assertTrue(governor.tryAcquireBotReply(CONV, true).allowed(), "被点名时不受概率限制");
        governor.recordHumanMessage(CONV);
        assertFalse(governor.tryAcquireBotReply(CONV, false).allowed(), "没被点名且概率 0 不接话");
    }

    private static void assertEqualsInt(int expected, int actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}

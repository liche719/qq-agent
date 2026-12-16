package com.liche.qqagent.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 运行时设置（2026-12-15）：默认值、覆盖、校验、恢复默认、机器人互聊参数。 */
class AgentSettingsServiceTest {

    private static AgentSettingsService service(AgentSettingRepository repository) {
        return new AgentSettingsService(repository, "Asia/Shanghai",
                true, true, 10, "interrupt", "", "", "", "", false, true, true);
    }

    private static AgentSetting row(String key, String value) {
        AgentSetting row = new AgentSetting();
        row.setSettingKey(key);
        row.setSettingValue(value);
        return row;
    }

    @Test
    void defaultsAreUsedWhenNoOverrides() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        AgentSettingsService settings = service(repository);

        assertEquals("哥哥", settings.ownerTitle());
        assertEquals("", settings.persona());
        assertTrue(settings.groupRequireMention());
        assertTrue(settings.groupAsOwner());
        assertEquals(10, settings.groupHistoryLimit());
        assertEquals("interrupt", settings.messageHandlingMode());
        assertTrue(settings.interruptEnabled());
        assertEquals("", settings.groupPrompt());
        assertFalse(settings.groupReplyBots());
        assertEquals(6, settings.groupReplyCooldownSeconds());
        assertEquals(0, settings.groupHourlyQuotaMin());
        assertEquals(10, settings.groupHourlyQuotaMax());
        assertEquals(3, settings.groupReplyDelayMinSeconds());
        assertEquals(10, settings.groupReplyDelayMaxSeconds());
        assertEquals(40, settings.groupSisterCallChancePercent());
        assertTrue(settings.groupProactiveChatEnabled());
        assertEquals(12, settings.groupProactiveQuietMinutes());
        assertEquals(30, settings.groupProactiveChancePercent());
        assertEquals(30, settings.groupProactiveMinIntervalMinutes());
        assertEquals(45, settings.groupBotChatCooldownSeconds());
        assertEquals(30, settings.groupBotChatHumanWindowMinutes());
        assertFalse(settings.toolProgressEnabled());
        assertTrue(settings.replySplitEnabled());
        assertFalse(settings.streamingEnabled());
        assertTrue(settings.allowedC2cOpenids().isEmpty());
        assertTrue(settings.allowedGroupOpenids().isEmpty());
    }

    @Test
    void existingRowsOverrideDefaultsAndUnknownKeysAreIgnored() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of(
                row("groupRequireMention", "false"),
                row("groupHistoryLimit", "7"),
                row("messageHandlingMode", "queue"),
                row("groupPrompt", "有个姐姐"),
                row("persona", "我是笨鱼"),
                row("groupSisterCallChancePercent", "60"),
                row("groupReplyBots", "true"),
                row("noSuchKey", "x")));
        AgentSettingsService settings = service(repository);

        assertFalse(settings.groupRequireMention());
        assertEquals(7, settings.groupHistoryLimit());
        assertEquals("queue", settings.messageHandlingMode());
        assertFalse(settings.interruptEnabled());
        assertEquals("有个姐姐", settings.groupPrompt());
        assertEquals("我是笨鱼", settings.persona());
        assertEquals(60, settings.groupSisterCallChancePercent());
        assertTrue(settings.groupReplyBots());
    }

    @Test
    void updateStoresValuesAndSnapshotReflectsThem() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("persona", "  我是笨鱼  ");
        body.put("groupRequireMention", false);
        body.put("groupHistoryLimit", 20);
        body.put("messageHandlingMode", "queue");
        body.put("groupPrompt", "  群里还有一个姐姐机器人  ");
        body.put("groupSisterCallChancePercent", 60);
        body.put("groupReplyBots", true);
        body.put("groupBotChatCooldownSeconds", 60);
        Map<String, Object> snapshot = settings.update(body);

        assertEquals("我是笨鱼", settings.persona());
        assertFalse(settings.groupRequireMention());
        assertEquals(20, settings.groupHistoryLimit());
        assertEquals("queue", settings.messageHandlingMode());
        assertEquals("群里还有一个姐姐机器人", settings.groupPrompt());
        assertEquals(60, settings.groupSisterCallChancePercent());
        assertTrue(settings.groupReplyBots());
        assertEquals(60, settings.groupBotChatCooldownSeconds());
        @SuppressWarnings("unchecked")
        Map<String, Object> overridden = (Map<String, Object>) snapshot.get("overridden");
        assertEquals(Boolean.TRUE, overridden.get("persona"));
        assertEquals(Boolean.TRUE, overridden.get("groupReplyBots"));
        assertEquals(Boolean.FALSE, overridden.get("groupAsOwner"));
        verify(repository, org.mockito.Mockito.atLeastOnce()).save(any(AgentSetting.class));
    }

    @Test
    void emptyStringOverridesDefaultAndNullResetsToDefault() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = new AgentSettingsService(repository, "Asia/Shanghai",
                true, true, 10, "interrupt", "默认群聊提示词", "默认人设", "", "", false, true, true);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("groupPrompt", "改过");
        settings.update(body);
        assertEquals("改过", settings.groupPrompt());

        body.put("groupPrompt", "");
        settings.update(body);
        assertEquals("", settings.groupPrompt(), "空字符串是明确设成空，不回落默认");

        body.put("groupPrompt", null);
        settings.update(body);
        assertEquals("默认群聊提示词", settings.groupPrompt(), "传 null 删除覆盖、恢复默认");
        verify(repository).deleteById("groupPrompt");
    }

    @Test
    void invalidValuesAreRejectedWithoutSaving() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        AgentSettingsService settings = service(repository);

        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("noSuchKey", 1)));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("groupRequireMention", "maybe")));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("groupHistoryLimit", "abc")));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("messageHandlingMode", "x")));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("groupPrompt", "字".repeat(2001))));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("persona", "字".repeat(4001))));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("groupReplyCooldownSeconds", "abc")));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("ownerTitle", "字".repeat(13))));
        verify(repository, never()).save(any(AgentSetting.class));
    }

    @Test
    void numbersAreClampedAndChineseModeLabelsAccepted() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        settings.update(Map.of("groupHistoryLimit", 999));
        assertEquals(50, settings.groupHistoryLimit());
        settings.update(Map.of("groupHistoryLimit", -5));
        assertEquals(0, settings.groupHistoryLimit());
        settings.update(Map.of("messageHandlingMode", "排队"));
        assertEquals("queue", settings.messageHandlingMode());
        settings.update(Map.of("messageHandlingMode", "插话"));
        assertEquals("interrupt", settings.messageHandlingMode());

        settings.update(Map.of("groupBotChatCooldownSeconds", -1, "groupBotChatHumanWindowMinutes", 99999,
                "groupReplyCooldownSeconds", 999, "groupHourlyQuotaMax", 99,
                "groupReplyDelayMaxSeconds", 999, "groupSisterCallChancePercent", 300));
        settings.update(Map.of("groupProactiveQuietMinutes", 1, "groupProactiveChancePercent", 300,
                "groupProactiveMinIntervalMinutes", 999));
        assertEquals(0, settings.groupBotChatCooldownSeconds());
        assertEquals(1440, settings.groupBotChatHumanWindowMinutes());
        assertEquals(120, settings.groupReplyCooldownSeconds());
        assertEquals(20, settings.groupHourlyQuotaMax());
        assertEquals(60, settings.groupReplyDelayMaxSeconds());
        assertEquals(100, settings.groupSisterCallChancePercent());
        assertEquals(100, settings.groupProactiveChancePercent());
        assertEquals(3, settings.groupProactiveQuietMinutes(), "安静分钟下限 3");
        assertEquals(240, settings.groupProactiveMinIntervalMinutes(), "间隔上限 240");
    }

    @Test
    void allowlistsAreEmptyByDefaultAndParsedFromSettings() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        assertTrue(settings.allowedC2cOpenids().isEmpty());
        assertTrue(settings.allowedGroupOpenids().isEmpty());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("allowedC2cOpenids", "  A1, A2\nA3 ");
        body.put("allowedGroupOpenids", "G1，qq-group:G2; G3");
        settings.update(body);

        assertEquals(java.util.Set.of("A1", "A2", "A3"), settings.allowedC2cOpenids());
        assertEquals(java.util.Set.of("G1", "G2", "G3"), settings.allowedGroupOpenids());
    }

    @Test
    void replyAndProgressSwitchesDefaultFromConfigAndCanBeOverridden() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        assertFalse(settings.toolProgressEnabled());
        assertTrue(settings.replySplitEnabled());
        assertFalse(settings.streamingEnabled());

        settings.update(Map.of("toolProgressEnabled", "true", "replySplitEnabled", "false",
                "streamingEnabled", true));
        assertTrue(settings.toolProgressEnabled());
        assertFalse(settings.replySplitEnabled());
        assertTrue(settings.streamingEnabled());
    }

    @Test
    void blankNonTextValueResetsToDefault() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);
        settings.update(Map.of("groupRequireMention", "false", "groupHistoryLimit", 3,
                "messageHandlingMode", "queue"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("groupRequireMention", "");
        body.put("groupHistoryLimit", "");
        body.put("messageHandlingMode", "");
        settings.update(body);

        assertTrue(settings.groupRequireMention(), "开关留空=恢复默认");
        assertEquals(10, settings.groupHistoryLimit(), "数字留空=恢复默认");
        assertEquals("interrupt", settings.messageHandlingMode(), "下拉留空=恢复默认");
    }

    @Test
    void quotaAndDelayRangesStayOrdered() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        settings.update(Map.of("groupHourlyQuotaMin", 8, "groupHourlyQuotaMax", 3,
                "groupReplyDelayMinSeconds", 12, "groupReplyDelayMaxSeconds", 5));
        assertEquals(8, settings.groupHourlyQuotaMin());
        assertEquals(8, settings.groupHourlyQuotaMax(), "上限小于下限时按上限=下限处理");
        assertEquals(12, settings.groupReplyDelayMinSeconds());
        assertEquals(12, settings.groupReplyDelayMaxSeconds(), "上限小于下限时按上限=下限处理");
    }

    @Test
    void ownerTitleCanBeChangedAndBlankFallsBackToDefault() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);
        assertEquals("哥哥", settings.ownerTitle());
        settings.update(Map.of("ownerTitle", "  主人  "));
        assertEquals("主人", settings.ownerTitle());
        settings.update(Map.of("ownerTitle", ""));
        assertEquals("哥哥", settings.ownerTitle(), "清空后回落默认「哥哥」");
    }

    @Test
    void promptDefaultsComeFromConfigWhenNoOverrides() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = new AgentSettingsService(repository, "Asia/Shanghai",
                true, true, 10, "interrupt", "默认群聊提示词", "默认人设", "", "", false, true, true);

        assertEquals("默认人设", settings.persona(), "没覆盖时人设默认=配置里的当前提示词（恢复默认不会丢）");
        assertEquals("默认群聊提示词", settings.groupPrompt(), "没覆盖时群聊补充默认=配置里的当前提示词");

        settings.update(Map.of("persona", "自定义人设"));
        assertEquals("自定义人设", settings.persona());
    }
}

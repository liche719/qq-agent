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

/** 运行时设置（2026-12-15）：默认值、覆盖、校验、恢复默认。 */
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

        assertTrue(settings.groupRequireMention());
        assertTrue(settings.groupAsOwner());
        assertEquals(10, settings.groupHistoryLimit());
        assertEquals("interrupt", settings.messageHandlingMode());
        assertTrue(settings.interruptEnabled());
        assertEquals("", settings.groupPrompt());
        assertEquals("", settings.directPrompt());
    }

    @Test
    void existingRowsOverrideDefaultsAndUnknownKeysAreIgnored() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of(
                row("groupRequireMention", "false"),
                row("groupHistoryLimit", "7"),
                row("messageHandlingMode", "queue"),
                row("groupPrompt", "有个姐姐"),
                row("noSuchKey", "x")));
        AgentSettingsService settings = service(repository);

        assertFalse(settings.groupRequireMention());
        assertEquals(7, settings.groupHistoryLimit());
        assertEquals("queue", settings.messageHandlingMode());
        assertFalse(settings.interruptEnabled());
        assertEquals("有个姐姐", settings.groupPrompt());
    }

    @Test
    void updateStoresValuesAndSnapshotReflectsThem() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("groupRequireMention", false);
        body.put("groupHistoryLimit", 20);
        body.put("messageHandlingMode", "queue");
        body.put("groupPrompt", "  群里还有一个姐姐机器人  ");
        body.put("directPrompt", "");
        Map<String, Object> snapshot = settings.update(body);

        assertFalse(settings.groupRequireMention());
        assertEquals(20, settings.groupHistoryLimit());
        assertEquals("queue", settings.messageHandlingMode());
        assertEquals("群里还有一个姐姐机器人", settings.groupPrompt());
        assertEquals("", settings.directPrompt());
        @SuppressWarnings("unchecked")
        Map<String, Object> overridden = (Map<String, Object>) snapshot.get("overridden");
        assertEquals(Boolean.TRUE, overridden.get("groupRequireMention"));
        assertEquals(Boolean.FALSE, overridden.get("groupAsOwner"));
        verify(repository, org.mockito.Mockito.atLeastOnce()).save(any(AgentSetting.class));
    }

    @Test
    void emptyStringOverridesDefaultAndNullResetsToDefault() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = new AgentSettingsService(repository, "Asia/Shanghai",
                true, true, 10, "interrupt", "默认私聊提示词", "", "", "", false, true, true);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("directPrompt", "改过");
        settings.update(body);
        assertEquals("改过", settings.directPrompt());

        body.put("directPrompt", "");
        settings.update(body);
        assertEquals("", settings.directPrompt(), "空字符串是明确设成空，不回落默认");

        body.put("directPrompt", null);
        settings.update(body);
        assertEquals("默认私聊提示词", settings.directPrompt(), "传 null 删除覆盖、恢复默认");
        verify(repository).deleteById("directPrompt");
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
    void whitelistCanBeClearedWithEmptyStringOrResetWithNull() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = new AgentSettingsService(repository, "Asia/Shanghai",
                true, true, 10, "interrupt", "", "", "DEFAULT-USER", "DEFAULT-GROUP", false, true, true);

        assertEquals(java.util.Set.of("DEFAULT-USER"), settings.allowedC2cOpenids());
        assertEquals(java.util.Set.of("DEFAULT-GROUP"), settings.allowedGroupOpenids());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("allowedC2cOpenids", "");
        settings.update(body);
        assertTrue(settings.allowedC2cOpenids().isEmpty(), "空字符串=明确清空");

        body.clear();
        body.put("allowedC2cOpenids", null);
        settings.update(body);
        assertEquals(java.util.Set.of("DEFAULT-USER"), settings.allowedC2cOpenids(), "null=恢复默认");
    }

    @Test
    void blankNonTextValueResetsToDefault() {
        AgentSettingRepository repository = mock(AgentSettingRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any(AgentSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AgentSettingsService settings = service(repository);
        settings.update(Map.of("groupRequireMention", "false", "groupHistoryLimit", 3,
                "messageHandlingMode", "queue"));
        assertFalse(settings.groupRequireMention());
        assertEquals(3, settings.groupHistoryLimit());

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
}

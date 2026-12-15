package com.liche.qqagent.controller;

import com.liche.qqagent.config.AlertProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 面板页签清单（2026-12-15）：设置页签改为前端手写 panel（kind=core）。 */
class AdminPanelControllerTest {

    @Test
    void panelsExposeSettingsAsCoreTab() {
        AdminPanelController controller = new AdminPanelController(new AlertProperties());
        Map<String, Object> result = controller.panels();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tabs = (List<Map<String, Object>>) result.get("tabs");
        Map<String, Object> settings = tabs.stream()
                .filter(tab -> "settings".equals(tab.get("key")))
                .findFirst().orElse(null);
        assertNotNull(settings, "设置页签必须存在");
        assertEquals("core", settings.get("kind"));
        assertEquals("设置", settings.get("label"));
        assertTrue(tabs.stream().anyMatch(tab -> "memory".equals(tab.get("key"))));
        assertTrue(tabs.stream().anyMatch(tab -> "overview".equals(tab.get("key"))));
    }
}

package com.liche.qqagent.controller;

import com.liche.qqagent.config.AlertProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 面板页签清单（2026-12-15）：设置页签由后端 descriptor 驱动，前端不用重建。 */
class AdminPanelControllerTest {

    @Test
    void panelsExposeSettingsTabWithFormsAndWeeklyActions() {
        AdminPanelController controller = new AdminPanelController(new AlertProperties());
        Map<String, Object> result = controller.panels();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tabs = (List<Map<String, Object>>) result.get("tabs");
        Map<String, Object> settings = tabs.stream()
                .filter(tab -> "settings".equals(tab.get("key")))
                .findFirst().orElse(null);
        assertNotNull(settings, "设置页签必须存在");
        assertEquals("descriptor", settings.get("kind"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) settings.get("sections");
        java.util.Set<String> fieldKeys = new java.util.LinkedHashSet<>();
        java.util.Set<String> endpoints = new java.util.LinkedHashSet<>();
        boolean hasWeeklyActions = false;
        for (Map<String, Object> section : sections) {
            String kind = String.valueOf(section.get("kind"));
            if ("form".equals(kind)) {
                assertEquals("/api/admin/settings", section.get("endpoint"));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> fields = (List<Map<String, Object>>) section.get("fields");
                for (Map<String, Object> field : fields) {
                    fieldKeys.add(String.valueOf(field.get("key")));
                }
            }
            if ("actions".equals(kind)) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> actions = (List<Map<String, Object>>) section.get("actions");
                for (Map<String, Object> action : actions) {
                    endpoints.add(String.valueOf(action.get("endpoint")));
                }
                hasWeeklyActions = true;
            }
        }
        assertTrue(fieldKeys.containsAll(java.util.Set.of("groupRequireMention", "groupAsOwner",
                "groupHistoryLimit", "groupPrompt", "messageHandlingMode", "directPrompt",
                "allowedC2cOpenids", "allowedGroupOpenids",
                "toolProgressEnabled", "replySplitEnabled", "streamingEnabled")),
                "设置字段缺失：" + fieldKeys);
        assertTrue(hasWeeklyActions, "记忆周报按钮组应存在");
        assertTrue(endpoints.stream().anyMatch(e -> e.startsWith("/api/admin/memory/weekly/generate?")), endpoints.toString());
        assertTrue(endpoints.contains("/api/admin/memory/weekly/apply"), endpoints.toString());
        assertFalse(tabs.isEmpty());
    }
}

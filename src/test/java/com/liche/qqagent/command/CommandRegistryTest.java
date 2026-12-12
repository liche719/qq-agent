package com.liche.qqagent.command;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandRegistryTest {
    private final CommandRegistry registry = new CommandRegistry(List.of(
            new Handler("help"), new Handler("memory"), new Handler("reminders"),
            new Handler("set-prompt"), new Handler("practice")));

    /**
     * 中文面板指令 → 内部命令。
     *
     * <p>2026-10-25「关怀模块」整块删除，`开启每日复盘 → care:daily` 这条别名随之消失，
     * 用例同步去掉（原断言早就过期了）。
     */
    @Test
    void handlesFriendlyPanelCommands() {
        assertEquals("memory:on", registry.tryHandle("开启自动记忆", "u").orElseThrow());
        assertEquals("set-prompt:", registry.tryHandle("设置助手人设", "u").orElseThrow());
        assertEquals("practice:interview", registry.tryHandle("模拟面试", "u").orElseThrow());
    }

    @Test
    void keepsSlashAndFullWidthSlashCompatibility() {
        assertEquals("memory:off", registry.tryHandle("/memory off", "u").orElseThrow());
        assertEquals("help:", registry.tryHandle("／help", "u").orElseThrow());
    }

    @Test
    void doesNotTreatUnrelatedTextAsCommand() {
        assertTrue(registry.tryHandle("你好，今天怎么样", "u").isEmpty());
    }

    private record Handler(String name) implements CommandHandler {
        @Override public String description() { return name; }
        @Override public String handle(String args, String userId) { return name + ":" + args; }
    }
}

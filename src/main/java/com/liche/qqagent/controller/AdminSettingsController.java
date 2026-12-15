package com.liche.qqagent.controller;

import com.liche.qqagent.config.AgentSettingsService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 笨鱼的运行时设置（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 设置页）。
 *
 * <p>当前支持：群聊仅回复 @ 机器人、群聊沿用主人设/记忆、群聊历史上下文条数、
 * 消息处理方式（排队/插话）、群聊补充提示词、私聊补充提示词。改完立刻生效、不用重启。
 *
 * <p>鉴权由 {@code AdminAccessFilter} 统一处理（{@code /api/admin/**}）。
 */
@RestController
@RequestMapping("/api/admin/settings")
public class AdminSettingsController {

    private final AgentSettingsService settings;

    public AdminSettingsController(AgentSettingsService settings) {
        this.settings = settings;
    }

    /** 所有设置项：当前值 / 默认值 / 是否被覆盖 + 标签/类型/说明（给前端渲染用） */
    @GetMapping
    public Map<String, Object> get() {
        return settings.snapshot();
    }

    /**
     * 保存若干设置项，请求体形如 {@code {"groupRequireMention": false, "groupPrompt": "…"}}。
     * 值为 {@code null} 表示恢复默认；空字符串则是明确设成空。
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> save(@RequestBody(required = false) Map<String, Object> body) {
        try {
            Map<String, Object> snapshot = settings.update(body);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("accepted", true);
            result.put("message", "已生效");
            result.putAll(snapshot);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException exception) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("accepted", false);
            error.put("message", exception.getMessage());
            error.putAll(settings.snapshot());
            return ResponseEntity.badRequest().body(error);
        }
    }
}

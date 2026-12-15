package com.liche.qqagent.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 笨鱼的运行时设置（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 的设置页）。
 *
 * <p>解决什么问题：原来群聊触发方式、群聊/私聊补充提示词、群聊历史条数、消息处理方式这些
 * 都是 {@code .env} + 重启才生效；而它们是"调一下看看效果、不合适马上改回来"的参数。
 * 现在统一存到 {@code agent_setting} 表，管理接口改完**立刻生效**，配置文件的默认值仍在
 * {@code application.yml} 里兜底。
 *
 * <p>语义与 {@link LlmScenarioEffortService} 一致：**一行 = 一个设置被覆盖过**；
 * 没有行 = 配置默认；传 {@code null} 删除该行（恢复默认）；传空字符串则是"明确设成空"
 * （用于清空补充提示词）。读走内存缓存，模型调用线程不查库。
 */
@Service
public class AgentSettingsService {

    private static final Logger log = LoggerFactory.getLogger(AgentSettingsService.class);

    public static final String KEY_DIRECT_PROMPT = "directPrompt";
    public static final String KEY_GROUP_PROMPT = "groupPrompt";
    public static final String KEY_GROUP_REQUIRE_MENTION = "groupRequireMention";
    public static final String KEY_GROUP_AS_OWNER = "groupAsOwner";
    public static final String KEY_GROUP_HISTORY_LIMIT = "groupHistoryLimit";
    public static final String KEY_MESSAGE_HANDLING_MODE = "messageHandlingMode";
    public static final String KEY_ALLOWED_C2C_OPENIDS = "allowedC2cOpenids";
    public static final String KEY_ALLOWED_GROUP_OPENIDS = "allowedGroupOpenids";
    public static final String KEY_TOOL_PROGRESS_ENABLED = "toolProgressEnabled";
    public static final String KEY_REPLY_SPLIT_ENABLED = "replySplitEnabled";
    public static final String KEY_STREAMING_ENABLED = "streamingEnabled";

    public static final String MODE_INTERRUPT = "interrupt";
    public static final String MODE_QUEUE = "queue";

    private static final int MAX_PROMPT_CHARS = 2000;
    private static final int MAX_HISTORY_LIMIT = 50;

    private static final Set<String> KNOWN_KEYS = Set.of(
            KEY_DIRECT_PROMPT, KEY_GROUP_PROMPT, KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER,
            KEY_GROUP_HISTORY_LIMIT, KEY_MESSAGE_HANDLING_MODE,
            KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS,
            KEY_TOOL_PROGRESS_ENABLED, KEY_REPLY_SPLIT_ENABLED, KEY_STREAMING_ENABLED);

    private final AgentSettingRepository repository;
    private final ZoneId zone;
    private final boolean defaultGroupRequireMention;
    private final boolean defaultGroupAsOwner;
    private final int defaultGroupHistoryLimit;
    private final String defaultMessageHandlingMode;
    private final String defaultDirectPrompt;
    private final String defaultGroupPrompt;
    private final String defaultAllowedC2cOpenids;
    private final String defaultAllowedGroupOpenids;
    private final boolean defaultToolProgressEnabled;
    private final boolean defaultReplySplitEnabled;
    private final boolean defaultStreamingEnabled;

    /** key → 覆盖值；只在启动时整表读一次，之后由 {@link #update} 维护 */
    private final Map<String, String> overrides = new ConcurrentHashMap<>();

    public AgentSettingsService(AgentSettingRepository repository,
                                @Value("${app.time-zone:Asia/Shanghai}") String timeZone,
                                @Value("${qq.group-require-mention:true}") boolean defaultGroupRequireMention,
                                @Value("${qq.group-as-owner:true}") boolean defaultGroupAsOwner,
                                @Value("${qq.group-history-limit:10}") int defaultGroupHistoryLimit,
                                @Value("${qq.message-handling-mode:interrupt}") String defaultMessageHandlingMode,
                                @Value("${qq.direct-prompt:}") String defaultDirectPrompt,
                                @Value("${qq.group-prompt:}") String defaultGroupPrompt,
                                @Value("${qq.allowed-c2c-openids:}") String defaultAllowedC2cOpenids,
                                @Value("${qq.allowed-group-openids:}") String defaultAllowedGroupOpenids,
                                @Value("${agent.tool-progress-enabled:false}") boolean defaultToolProgressEnabled,
                                @Value("${agent.reply-split.enabled:true}") boolean defaultReplySplitEnabled,
                                @Value("${agent.reply-split.disable-stream:true}") boolean defaultStreamDisabled) {
        this.repository = repository;
        this.zone = parseZone(timeZone);
        this.defaultGroupRequireMention = defaultGroupRequireMention;
        this.defaultGroupAsOwner = defaultGroupAsOwner;
        this.defaultGroupHistoryLimit = clampHistoryLimit(defaultGroupHistoryLimit);
        this.defaultMessageHandlingMode = normalizeMode(defaultMessageHandlingMode, MODE_INTERRUPT);
        this.defaultDirectPrompt = defaultDirectPrompt == null ? "" : defaultDirectPrompt;
        this.defaultGroupPrompt = defaultGroupPrompt == null ? "" : defaultGroupPrompt;
        this.defaultAllowedC2cOpenids = defaultAllowedC2cOpenids == null ? "" : defaultAllowedC2cOpenids;
        this.defaultAllowedGroupOpenids = defaultAllowedGroupOpenids == null ? "" : defaultAllowedGroupOpenids;
        this.defaultToolProgressEnabled = defaultToolProgressEnabled;
        this.defaultReplySplitEnabled = defaultReplySplitEnabled;
        this.defaultStreamingEnabled = !defaultStreamDisabled;
        for (AgentSetting row : repository.findAll()) {
            if (row == null || row.getSettingKey() == null || row.getSettingValue() == null) {
                continue;
            }
            if (!KNOWN_KEYS.contains(row.getSettingKey())) {
                log.warn("运行时设置里有不认识的 key，已忽略：{}", row.getSettingKey());
                continue;
            }
            overrides.put(row.getSettingKey(), row.getSettingValue());
        }
        if (!overrides.isEmpty()) {
            log.info("运行时设置覆盖值已加载：{}", overrides.keySet());
        }
    }

    public String directPrompt() {
        return text(KEY_DIRECT_PROMPT, defaultDirectPrompt);
    }

    public String groupPrompt() {
        return text(KEY_GROUP_PROMPT, defaultGroupPrompt);
    }

    public boolean groupRequireMention() {
        return bool(KEY_GROUP_REQUIRE_MENTION, defaultGroupRequireMention);
    }

    public boolean groupAsOwner() {
        return bool(KEY_GROUP_AS_OWNER, defaultGroupAsOwner);
    }

    /** 群聊被 @ 时带几条群历史作背景（0 = 不带） */
    public int groupHistoryLimit() {
        String raw = overrides.get(KEY_GROUP_HISTORY_LIMIT);
        if (raw == null) {
            return defaultGroupHistoryLimit;
        }
        try {
            return clampHistoryLimit(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException exception) {
            return defaultGroupHistoryLimit;
        }
    }

    /** 私聊白名单（openid）；空集合 = 不限制 */
    public java.util.Set<String> allowedC2cOpenids() {
        return parseOpenidSet(text(KEY_ALLOWED_C2C_OPENIDS, defaultAllowedC2cOpenids), false);
    }

    /** 是否展示工具调用进度（「正在搜索…」这类过程消息） */
    public boolean toolProgressEnabled() {
        return bool(KEY_TOOL_PROGRESS_ENABLED, defaultToolProgressEnabled);
    }

    /** 是否启用多气泡回复 */
    public boolean replySplitEnabled() {
        return bool(KEY_REPLY_SPLIT_ENABLED, defaultReplySplitEnabled);
    }

    /** 是否允许流式输出（与多气泡冲突：开着时第一条气泡流式回放） */
    public boolean streamingEnabled() {
        return bool(KEY_STREAMING_ENABLED, defaultStreamingEnabled);
    }

    /** 群白名单（group_openid，可带 qq-group: 前缀）；空集合 = 不限制 */
    public java.util.Set<String> allowedGroupOpenids() {
        return parseOpenidSet(text(KEY_ALLOWED_GROUP_OPENIDS, defaultAllowedGroupOpenids), true);
    }

    private static java.util.Set<String> parseOpenidSet(String raw, boolean stripGroupPrefix) {
        if (raw == null || raw.isBlank()) {
            return java.util.Set.of();
        }
        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        for (String part : raw.split("[\\s,，;；]+")) {
            String value = part.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (stripGroupPrefix && value.startsWith(com.liche.qqagent.channel.ConversationIds.QQ_GROUP_PREFIX)) {
                value = value.substring(com.liche.qqagent.channel.ConversationIds.QQ_GROUP_PREFIX.length());
            }
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return java.util.Set.copyOf(result);
    }

    /** {@link #MODE_QUEUE}（排队，等当前这轮跑完再处理）或 {@link #MODE_INTERRUPT}（插话，并入进行中的一轮） */
    public String messageHandlingMode() {
        String raw = overrides.get(KEY_MESSAGE_HANDLING_MODE);
        return normalizeMode(raw, defaultMessageHandlingMode);
    }

    public boolean interruptEnabled() {
        return !MODE_QUEUE.equals(messageHandlingMode());
    }

    /**
     * 更新若干设置项。key 不存在/值非法抛 {@link IllegalArgumentException}（调用方返回 400）。
     * 值为 null 表示删除覆盖、恢复配置默认。
     */
    public synchronized Map<String, Object> update(Map<String, Object> body) {
        if (body != null) {
            for (Map.Entry<String, Object> entry : body.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (key == null || !KNOWN_KEYS.contains(key)) {
                    throw new IllegalArgumentException("不认识的设置项：" + key);
                }
                if (value == null) {
                    repository.deleteById(key);
                    overrides.remove(key);
                    continue;
                }
                String stored = normalizeForStorage(key, value);
                if (stored == null) {
                    // 非文本项留空 = 恢复默认（表单的下拉/数字清空时发来空串）
                    repository.deleteById(key);
                    overrides.remove(key);
                    continue;
                }
                AgentSetting row = new AgentSetting();
                row.setSettingKey(key);
                row.setSettingValue(stored);
                row.setUpdatedAt(LocalDateTime.now(zone));
                repository.save(row);
                overrides.put(key, stored);
            }
        }
        return snapshot();
    }

    /** 面板/管理接口用的完整快照：当前值、默认值、哪些被覆盖过，以及每项的标签/类型/说明 */
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> items = new ArrayList<>();
        String[] keys = {KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER, KEY_GROUP_HISTORY_LIMIT,
                KEY_MESSAGE_HANDLING_MODE, KEY_GROUP_PROMPT, KEY_DIRECT_PROMPT,
                KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS,
                KEY_TOOL_PROGRESS_ENABLED, KEY_REPLY_SPLIT_ENABLED, KEY_STREAMING_ENABLED};
        for (String key : keys) {
            items.add(item(key));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, Object> defaults = new LinkedHashMap<>();
        Map<String, Boolean> overridden = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            String key = String.valueOf(item.get("key"));
            values.put(key, item.get("value"));
            defaults.put(key, item.get("defaultValue"));
            overridden.put(key, Boolean.TRUE.equals(item.get("overridden")));
        }
        result.put("values", values);
        result.put("defaults", defaults);
        result.put("overridden", overridden);
        return result;
    }

    private Map<String, Object> item(String key) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("overridden", overrides.containsKey(key));
        switch (key) {
            case KEY_GROUP_REQUIRE_MENTION -> {
                item.put("label", "群聊仅回复 @ 机器人的消息");
                item.put("type", "boolean");
                item.put("description", "关掉后，群里别人的每条人类消息都会回（另一个机器人的消息始终忽略）");
                item.put("value", groupRequireMention());
                item.put("defaultValue", defaultGroupRequireMention);
            }
            case KEY_GROUP_AS_OWNER -> {
                item.put("label", "群聊沿用主人设与记忆");
                item.put("type", "boolean");
                item.put("description", "开着时群里的笨鱼就是主人那只（人设/记忆/工具借用机主，会话历史独立）；关掉后群当独立租户");
                item.put("value", groupAsOwner());
                item.put("defaultValue", defaultGroupAsOwner);
            }
            case KEY_GROUP_HISTORY_LIMIT -> {
                item.put("label", "群聊历史上下文条数");
                item.put("type", "number");
                item.put("description", "被 @ 时把群里最近几条消息当背景给模型（含没 @ 它的、另一个机器人的）；0=不带");
                item.put("min", 0);
                item.put("max", MAX_HISTORY_LIMIT);
                item.put("value", groupHistoryLimit());
                item.put("defaultValue", defaultGroupHistoryLimit);
            }
            case KEY_MESSAGE_HANDLING_MODE -> {
                item.put("label", "消息处理方式");
                item.put("type", "select");
                item.put("description", "排队：当前任务结束后处理新消息；插话：进行中的新消息立即并入当前任务");
                item.put("options", List.of(
                        Map.of("value", MODE_QUEUE, "label", "排队"),
                        Map.of("value", MODE_INTERRUPT, "label", "插话")));
                item.put("value", messageHandlingMode());
                item.put("defaultValue", defaultMessageHandlingMode);
            }
            case KEY_GROUP_PROMPT -> {
                item.put("label", "群聊补充提示词");
                item.put("type", "textarea");
                item.put("description", "只在群聊里追加到人设后面（例如：群里还有一个姐姐机器人，不是每条消息都在跟你说话）");
                item.put("maxLength", MAX_PROMPT_CHARS);
                item.put("value", groupPrompt());
                item.put("defaultValue", defaultGroupPrompt);
            }
            case KEY_ALLOWED_C2C_OPENIDS -> {
                item.put("label", "私聊白名单（openid）");
                item.put("type", "textarea");
                item.put("description", "留空=谁都能私聊；填了之后只有名单里的 QQ openid 能私聊（逗号/换行分隔）");
                item.put("maxLength", MAX_PROMPT_CHARS);
                item.put("value", text(KEY_ALLOWED_C2C_OPENIDS, defaultAllowedC2cOpenids));
                item.put("defaultValue", defaultAllowedC2cOpenids);
            }
            case KEY_ALLOWED_GROUP_OPENIDS -> {
                item.put("label", "群聊白名单（group_openid）");
                item.put("type", "textarea");
                item.put("description", "留空=任何群都能用；填了之后只有名单里的群会收到笨鱼的回复（逗号/换行分隔）");
                item.put("maxLength", MAX_PROMPT_CHARS);
                item.put("value", text(KEY_ALLOWED_GROUP_OPENIDS, defaultAllowedGroupOpenids));
                item.put("defaultValue", defaultAllowedGroupOpenids);
            }
            case KEY_TOOL_PROGRESS_ENABLED -> {
                item.put("label", "显示工具调用进度");
                item.put("type", "boolean");
                item.put("description", "工具干活时推「正在搜索…」「正在看视频…」这类过程消息");
                item.put("value", toolProgressEnabled());
                item.put("defaultValue", defaultToolProgressEnabled);
            }
            case KEY_REPLY_SPLIT_ENABLED -> {
                item.put("label", "多气泡回复");
                item.put("type", "boolean");
                item.put("description", "把一条长回复拆成 1~4 个气泡发（更像人；关掉=整条一次发）");
                item.put("value", replySplitEnabled());
                item.put("defaultValue", defaultReplySplitEnabled);
            }
            case KEY_STREAMING_ENABLED -> {
                item.put("label", "流式输出");
                item.put("type", "boolean");
                item.put("description", "回复边生成边显示（与多气泡冲突：开着时第一条气泡流式回放）");
                item.put("value", streamingEnabled());
                item.put("defaultValue", defaultStreamingEnabled);
            }
            default -> {
                item.put("label", "私聊补充提示词");
                item.put("type", "textarea");
                item.put("description", "只在私聊里追加到人设后面");
                item.put("maxLength", MAX_PROMPT_CHARS);
                item.put("value", directPrompt());
                item.put("defaultValue", defaultDirectPrompt);
            }
        }
        return item;
    }

    private String normalizeForStorage(String key, Object value) {
        switch (key) {
            case KEY_DIRECT_PROMPT, KEY_GROUP_PROMPT,
                    KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS -> {
                return clipPrompt(String.valueOf(value));
            }
            case KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER,
                    KEY_TOOL_PROGRESS_ENABLED, KEY_REPLY_SPLIT_ENABLED, KEY_STREAMING_ENABLED -> {
                if (value instanceof String text && text.isBlank()) {
                    return null;
                }
                return String.valueOf(parseBoolean(value));
            }
            case KEY_GROUP_HISTORY_LIMIT -> {
                if (value instanceof String text && text.isBlank()) {
                    return null;
                }
                return String.valueOf(clampHistoryLimit(parseInt(value)));
            }
            case KEY_MESSAGE_HANDLING_MODE -> {
                if (value instanceof String text && text.isBlank()) {
                    return null;
                }
                String mode = normalizeMode(String.valueOf(value), null);
                if (mode == null) {
                    throw new IllegalArgumentException("消息处理方式只能是 queue（排队）或 interrupt（插话）");
                }
                return mode;
            }
            default -> throw new IllegalArgumentException("不认识的设置项：" + key);
        }
    }

    private static String clipPrompt(String value) {
        String text = value == null ? "" : value.strip();
        if (text.length() > MAX_PROMPT_CHARS) {
            throw new IllegalArgumentException("补充提示词太长了（最多 " + MAX_PROMPT_CHARS + " 字）");
        }
        return text;
    }

    private static boolean parseBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(value).trim().toLowerCase();
        if ("true".equals(text) || "1".equals(text)) {
            return true;
        }
        if ("false".equals(text) || "0".equals(text)) {
            return false;
        }
        throw new IllegalArgumentException("开关值不合法：" + value);
    }

    private static int parseInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("数字不合法：" + value);
        }
    }

    private static int clampHistoryLimit(int value) {
        return Math.max(0, Math.min(MAX_HISTORY_LIMIT, value));
    }

    private static String normalizeMode(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String text = raw.trim().toLowerCase();
        if (MODE_QUEUE.equals(text) || "排队".equals(text)) {
            return MODE_QUEUE;
        }
        if (MODE_INTERRUPT.equals(text) || "插话".equals(text)) {
            return MODE_INTERRUPT;
        }
        return fallback;
    }

    private String text(String key, String fallback) {
        String value = overrides.get(key);
        return value == null ? fallback : value;
    }

    private boolean bool(String key, boolean fallback) {
        String value = overrides.get(key);
        if (value == null) {
            return fallback;
        }
        try {
            return parseBoolean(value);
        } catch (IllegalArgumentException exception) {
            return fallback;
        }
    }

    private static ZoneId parseZone(String raw) {
        try {
            return ZoneId.of(raw == null || raw.isBlank() ? "Asia/Shanghai" : raw.trim());
        } catch (RuntimeException exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }
}

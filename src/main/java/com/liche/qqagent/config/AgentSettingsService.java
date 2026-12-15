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
 * 笨鱼的运行时设置（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 的设置页；面板「设置」页签）。
 *
 * <p>解决什么问题：群聊触发方式、人设/群聊提示词、历史条数、消息处理方式、回复体验、机器人互聊等
 * 原来都是 {@code .env} + 重启才生效；它们是"调一下看看效果、不合适马上改回来"的参数。
 * 现在统一存到 {@code agent_setting} 表，管理接口改完**立刻生效**，配置文件的默认值兜底。
 *
 * <p>语义与 {@link LlmScenarioEffortService} 一致：**一行 = 一个设置被覆盖过**；
 * 没有行 = 配置默认；传 {@code null} 删除该行（恢复默认）；传空字符串则是"明确设成空"
 * （用于清空文本项）；非文本项传空串也按恢复默认处理（表单清空）。
 */
@Service
public class AgentSettingsService {

    private static final Logger log = LoggerFactory.getLogger(AgentSettingsService.class);

    public static final String KEY_OWNER_TITLE = "ownerTitle";
    public static final String KEY_PERSONA = "persona";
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
    public static final String KEY_GROUP_REPLY_BOTS = "groupReplyBots";
    public static final String KEY_GROUP_BOT_COOLDOWN = "groupBotChatCooldownSeconds";
    public static final String KEY_GROUP_BOT_HUMAN_WINDOW = "groupBotChatHumanWindowMinutes";
    public static final String KEY_GROUP_BOT_CHANCE = "groupBotChatChancePercent";
    public static final String KEY_GROUP_REPLY_COOLDOWN = "groupReplyCooldownSeconds";
    public static final String KEY_GROUP_HOURLY_QUOTA_MIN = "groupHourlyQuotaMin";
    public static final String KEY_GROUP_HOURLY_QUOTA_MAX = "groupHourlyQuotaMax";
    public static final String KEY_GROUP_REPLY_DELAY_MIN = "groupReplyDelayMinSeconds";
    public static final String KEY_GROUP_REPLY_DELAY_MAX = "groupReplyDelayMaxSeconds";
    public static final String KEY_GROUP_PRIVATE_CHIME = "groupPrivateChimePercent";
    /** 顺口叫姐姐/妹妹的概率（%）：每轮随机提示词注入；直接写称呼，不用 @ */
    public static final String KEY_GROUP_SISTER_CALL_CHANCE = "groupSisterCallChancePercent";
    /** 你安静时，小汐会不会自己找姐姐开话题（模板由代码挑；知夏的回应走名字命中/LLM） */
    public static final String KEY_GROUP_PROACTIVE_ENABLED = "groupProactiveChatEnabled";
    /** 群里安静多少分钟后才可能自己开话题 */
    public static final String KEY_GROUP_PROACTIVE_QUIET_MINUTES = "groupProactiveQuietMinutes";
    /** 每 60 秒检查一次时开话题的概率（%），默认 30；0 = 关闭 */
    public static final String KEY_GROUP_PROACTIVE_CHANCE = "groupProactiveChancePercent";
    /** 两次自己开话题的最小间隔（分钟），默认 30 */
    public static final String KEY_GROUP_PROACTIVE_MIN_INTERVAL = "groupProactiveMinIntervalMinutes";

    public static final String MODE_INTERRUPT = "interrupt";
    public static final String MODE_QUEUE = "queue";

    private static final int MAX_PROMPT_CHARS = 2000;
    private static final int MAX_PERSONA_CHARS = 4000;
    private static final int MAX_HISTORY_LIMIT = 50;
    private static final int MAX_OPENID_TEXT_CHARS = 2000;
    private static final int MAX_APP_ID_CHARS = 64;

    private static final boolean DEFAULT_GROUP_REPLY_BOTS = false;
    private static final int DEFAULT_GROUP_BOT_COOLDOWN = 45;
    private static final int DEFAULT_GROUP_BOT_HUMAN_WINDOW = 30;
    private static final int DEFAULT_GROUP_BOT_CHANCE = 50;
    private static final int DEFAULT_GROUP_REPLY_COOLDOWN = 6;
    private static final int DEFAULT_GROUP_HOURLY_QUOTA_MIN = 0;
    private static final int DEFAULT_GROUP_HOURLY_QUOTA_MAX = 10;
    private static final int DEFAULT_GROUP_REPLY_DELAY_MIN = 3;
    private static final int DEFAULT_GROUP_REPLY_DELAY_MAX = 10;
    private static final int DEFAULT_GROUP_PRIVATE_CHIME = 30;
    private static final int DEFAULT_GROUP_SISTER_CALL_CHANCE = 40;
    private static final boolean DEFAULT_GROUP_PROACTIVE_ENABLED = true;
    private static final int DEFAULT_GROUP_PROACTIVE_QUIET_MINUTES = 12;
    private static final int DEFAULT_GROUP_PROACTIVE_CHANCE = 30;
    private static final int DEFAULT_GROUP_PROACTIVE_MIN_INTERVAL = 30;
    private static final String DEFAULT_OWNER_TITLE = "哥哥";

    private static final Set<String> KNOWN_KEYS = Set.of(
            KEY_PERSONA, KEY_GROUP_PROMPT, KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER,
            KEY_GROUP_HISTORY_LIMIT, KEY_MESSAGE_HANDLING_MODE,
            KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS,
            KEY_TOOL_PROGRESS_ENABLED, KEY_REPLY_SPLIT_ENABLED, KEY_STREAMING_ENABLED,
            KEY_GROUP_REPLY_BOTS, KEY_GROUP_BOT_COOLDOWN,
            KEY_GROUP_BOT_HUMAN_WINDOW, KEY_GROUP_BOT_CHANCE,
            KEY_GROUP_REPLY_COOLDOWN, KEY_GROUP_HOURLY_QUOTA_MIN, KEY_GROUP_HOURLY_QUOTA_MAX,
            KEY_GROUP_REPLY_DELAY_MIN, KEY_GROUP_REPLY_DELAY_MAX,
            KEY_OWNER_TITLE, KEY_GROUP_PRIVATE_CHIME, KEY_GROUP_SISTER_CALL_CHANCE,
            KEY_GROUP_PROACTIVE_ENABLED, KEY_GROUP_PROACTIVE_QUIET_MINUTES,
            KEY_GROUP_PROACTIVE_CHANCE, KEY_GROUP_PROACTIVE_MIN_INTERVAL);

    private final AgentSettingRepository repository;
    private final ZoneId zone;
    private final boolean defaultGroupRequireMention;
    private final boolean defaultGroupAsOwner;
    private final int defaultGroupHistoryLimit;
    private final String defaultMessageHandlingMode;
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
                                @Value("${qq.group-require-mention:false}") boolean defaultGroupRequireMention,
                                @Value("${qq.group-as-owner:true}") boolean defaultGroupAsOwner,
                                @Value("${qq.group-history-limit:10}") int defaultGroupHistoryLimit,
                                @Value("${qq.message-handling-mode:interrupt}") String defaultMessageHandlingMode,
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

    /** 两姐妹怎么称呼用户（提示词/私聊告状/随机提示里都用它；默认「哥哥」） */
    public String ownerTitle() {
        String value = text(KEY_OWNER_TITLE, DEFAULT_OWNER_TITLE);
        return value == null || value.isBlank() ? DEFAULT_OWNER_TITLE : value;
    }

    /** 人设 / 私聊提示词（空 = 用用户档案里原来的 persona） */
    public String persona() {
        return text(KEY_PERSONA, "");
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
        return intValue(KEY_GROUP_HISTORY_LIMIT, defaultGroupHistoryLimit, 0, MAX_HISTORY_LIMIT);
    }

    /** {@link #MODE_QUEUE}（排队）或 {@link #MODE_INTERRUPT}（插话） */
    public String messageHandlingMode() {
        return normalizeMode(overrides.get(KEY_MESSAGE_HANDLING_MODE), defaultMessageHandlingMode);
    }

    public boolean interruptEnabled() {
        return !MODE_QUEUE.equals(messageHandlingMode());
    }

    public boolean toolProgressEnabled() {
        return bool(KEY_TOOL_PROGRESS_ENABLED, defaultToolProgressEnabled);
    }

    public boolean replySplitEnabled() {
        return bool(KEY_REPLY_SPLIT_ENABLED, defaultReplySplitEnabled);
    }

    public boolean streamingEnabled() {
        return bool(KEY_STREAMING_ENABLED, defaultStreamingEnabled);
    }

    /** 私聊白名单（openid）；空集合 = 不限制 */
    public Set<String> allowedC2cOpenids() {
        return parseOpenidSet(text(KEY_ALLOWED_C2C_OPENIDS, defaultAllowedC2cOpenids), false);
    }

    /** 群白名单（group_openid，可带 qq-group: 前缀）；空集合 = 不限制 */
    public Set<String> allowedGroupOpenids() {
        return parseOpenidSet(text(KEY_ALLOWED_GROUP_OPENIDS, defaultAllowedGroupOpenids), true);
    }

    /** 群里两次接话的最小间隔（秒）；被 @ 点名可突破；0 = 不限 */
    public int groupReplyCooldownSeconds() {
        return intValue(KEY_GROUP_REPLY_COOLDOWN, DEFAULT_GROUP_REPLY_COOLDOWN, 0, 120);
    }

    /** 每个整点小时的随机额度下限（含） */
    public int groupHourlyQuotaMin() {
        return intValue(KEY_GROUP_HOURLY_QUOTA_MIN, DEFAULT_GROUP_HOURLY_QUOTA_MIN, 0, 20);
    }

    /** 每个整点小时的随机额度上限（含）；随机值在 [min, max] 之间，至少 0 条、最多 10 条（默认 0~10） */
    public int groupHourlyQuotaMax() {
        int min = groupHourlyQuotaMin();
        return Math.max(min, intValue(KEY_GROUP_HOURLY_QUOTA_MAX, DEFAULT_GROUP_HOURLY_QUOTA_MAX, 0, 20));
    }

    /** 回复前随机等待的下限（秒）：从触发消息到达开始算，凑够随机目标再发，制造真人感 */
    public int groupReplyDelayMinSeconds() {
        return intValue(KEY_GROUP_REPLY_DELAY_MIN, DEFAULT_GROUP_REPLY_DELAY_MIN, 0, 30);
    }

    /** 回复前随机等待的上限（秒）；0~0 = 不延迟 */
    public int groupReplyDelayMaxSeconds() {
        int min = groupReplyDelayMinSeconds();
        return Math.max(min, intValue(KEY_GROUP_REPLY_DELAY_MAX, DEFAULT_GROUP_REPLY_DELAY_MAX, 0, 60));
    }

    /** 机主私聊后，笨鱼随机到群里冒泡（说一嘴私聊内容）的概率（%）；0 = 关闭；默认 30 */
    public int groupPrivateChimePercent() {
        return intValue(KEY_GROUP_PRIVATE_CHIME, DEFAULT_GROUP_PRIVATE_CHIME, 0, 100);
    }

    /** 每轮群聊回复随机"顺口叫姐姐"的提示概率（%）；直接写「姐姐」，不用 @；默认 40 */
    public int groupSisterCallChancePercent() {
        return intValue(KEY_GROUP_SISTER_CALL_CHANCE, DEFAULT_GROUP_SISTER_CALL_CHANCE, 0, 100);
    }

    /** 是否允许接另一个机器人的消息（受下方冷却/在线窗口约束） */
    public boolean groupReplyBots() {
        return bool(KEY_GROUP_REPLY_BOTS, DEFAULT_GROUP_REPLY_BOTS);
    }

    public int groupBotChatCooldownSeconds() {
        return intValue(KEY_GROUP_BOT_COOLDOWN, DEFAULT_GROUP_BOT_COOLDOWN, 0, 600);
    }

    /** 0 = 不限 */
    public int groupBotChatHumanWindowMinutes() {
        return intValue(KEY_GROUP_BOT_HUMAN_WINDOW, DEFAULT_GROUP_BOT_HUMAN_WINDOW, 0, 1440);
    }

    /** 没被点名时接话概率（0 = 只在被 @/叫到时回；100 = 每次都接） */
    public int groupBotChatChancePercent() {
        return intValue(KEY_GROUP_BOT_CHANCE, DEFAULT_GROUP_BOT_CHANCE, 0, 100);
    }

    /** 你安静时，小汐会不会自己找姐姐开话题（默认开） */
    public boolean groupProactiveChatEnabled() {
        return bool(KEY_GROUP_PROACTIVE_ENABLED, DEFAULT_GROUP_PROACTIVE_ENABLED);
    }

    /** 群里安静多少分钟后才可能自己开话题（默认 12 分钟） */
    public int groupProactiveQuietMinutes() {
        return intValue(KEY_GROUP_PROACTIVE_QUIET_MINUTES, DEFAULT_GROUP_PROACTIVE_QUIET_MINUTES, 3, 120);
    }

    /** 每分钟检查一次时开话题的概率（%）；默认 30，0 = 关闭 */
    public int groupProactiveChancePercent() {
        return intValue(KEY_GROUP_PROACTIVE_CHANCE, DEFAULT_GROUP_PROACTIVE_CHANCE, 0, 100);
    }

    /** 两次自己开话题的最小间隔（分钟）；默认 30 */
    public int groupProactiveMinIntervalMinutes() {
        return intValue(KEY_GROUP_PROACTIVE_MIN_INTERVAL, DEFAULT_GROUP_PROACTIVE_MIN_INTERVAL, 5, 240);
    }

    private static Set<String> parseOpenidSet(String raw, boolean stripGroupPrefix) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> result = new java.util.LinkedHashSet<>();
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
        return Set.copyOf(result);
    }

    /**
     * 更新若干设置项。key 不存在/值非法抛 {@link IllegalArgumentException}（调用方返回 400）。
     * 值为 null 表示删除覆盖、恢复配置默认；文本项空串是"明确设成空"，其它项空串等于恢复默认。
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
        String[] keys = {
                KEY_OWNER_TITLE, KEY_PERSONA, KEY_GROUP_PROMPT,
                KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER, KEY_GROUP_HISTORY_LIMIT,
                KEY_MESSAGE_HANDLING_MODE,
                KEY_GROUP_REPLY_COOLDOWN,
                KEY_GROUP_HOURLY_QUOTA_MIN, KEY_GROUP_HOURLY_QUOTA_MAX,
                KEY_GROUP_REPLY_DELAY_MIN, KEY_GROUP_REPLY_DELAY_MAX,
                KEY_REPLY_SPLIT_ENABLED, KEY_STREAMING_ENABLED, KEY_TOOL_PROGRESS_ENABLED,
                KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS,
                KEY_GROUP_REPLY_BOTS, KEY_GROUP_BOT_COOLDOWN,
                KEY_GROUP_BOT_HUMAN_WINDOW, KEY_GROUP_BOT_CHANCE,
                KEY_GROUP_PRIVATE_CHIME, KEY_GROUP_SISTER_CALL_CHANCE,
                KEY_GROUP_PROACTIVE_ENABLED, KEY_GROUP_PROACTIVE_QUIET_MINUTES,
                KEY_GROUP_PROACTIVE_CHANCE, KEY_GROUP_PROACTIVE_MIN_INTERVAL};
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
            case KEY_OWNER_TITLE -> {
                item.put("label", "对用户的称呼");
                item.put("type", "text");
                item.put("description", "两姐妹怎么称呼你：人设/群聊提示词、私聊告状、随机提示里都用它；默认「哥哥」；以后可随时改");
                item.put("maxLength", 12);
                item.put("value", ownerTitle());
                item.put("defaultValue", DEFAULT_OWNER_TITLE);
            }
            case KEY_PERSONA -> {
                item.put("label", "人设 / 私聊提示词");
                item.put("type", "textarea");
                item.put("description", "小汐的性格与说话方式；私聊直接用它，群聊会再叠加群聊补充提示词");
                item.put("maxLength", MAX_PERSONA_CHARS);
                item.put("value", persona());
                item.put("defaultValue", "");
            }
            case KEY_GROUP_PROMPT -> {
                item.put("label", "群聊补充提示词");
                item.put("type", "textarea");
                item.put("description", "只在群聊里追加到人设后面（例如：姐姐是谁、什么时候该安静、想跟姐姐说话就写 @姐姐）");
                item.put("maxLength", MAX_PROMPT_CHARS);
                item.put("value", groupPrompt());
                item.put("defaultValue", defaultGroupPrompt);
            }
            case KEY_GROUP_REQUIRE_MENTION -> {
                item.put("label", "群聊仅回复 @ 机器人的消息");
                item.put("type", "boolean");
                item.put("description", "默认关：群里人类消息都会按节奏接话，不用 @。开启后只回 @/点名它的消息——会漏掉普通聊天，不建议常开");
                item.put("value", groupRequireMention());
                item.put("defaultValue", defaultGroupRequireMention);
            }
            case KEY_GROUP_REPLY_COOLDOWN -> {
                item.put("label", "两次回复最小间隔");
                item.put("type", "number");
                item.put("description", "小汐两次接话至少隔几秒（@ 或叫名字可突破）；默认 6 秒，避免你一句我一句秒回刷屏");
                item.put("min", 0);
                item.put("max", 120);
                item.put("value", groupReplyCooldownSeconds());
                item.put("defaultValue", DEFAULT_GROUP_REPLY_COOLDOWN);
            }
            case KEY_GROUP_HOURLY_QUOTA_MIN -> {
                item.put("label", "每小时随机额度·最少");
                item.put("type", "number");
                item.put("description", "每个整点小时随机给一个「自主发言」额度（回姐姐的话、私聊冒泡等；回你不占额度）；这里是最少几条，默认 0");
                item.put("min", 0);
                item.put("max", 20);
                item.put("value", groupHourlyQuotaMin());
                item.put("defaultValue", DEFAULT_GROUP_HOURLY_QUOTA_MIN);
            }
            case KEY_GROUP_HOURLY_QUOTA_MAX -> {
                item.put("label", "每小时随机额度·最多");
                item.put("type", "number");
                item.put("description", "每个整点小时自主发言额度的上限；默认 10。整点重新随机，小汐会知道自己还剩几条、离整点还有多久");
                item.put("min", 0);
                item.put("max", 20);
                item.put("value", groupHourlyQuotaMax());
                item.put("defaultValue", DEFAULT_GROUP_HOURLY_QUOTA_MAX);
            }
            case KEY_GROUP_REPLY_DELAY_MIN -> {
                item.put("label", "回复随机延迟·最少");
                item.put("type", "number");
                item.put("description", "群里回复前随机等几秒再发（从最新触发消息到达开始算，生成耗时抵扣）；默认最少 3 秒，制造真人感");
                item.put("min", 0);
                item.put("max", 30);
                item.put("value", groupReplyDelayMinSeconds());
                item.put("defaultValue", DEFAULT_GROUP_REPLY_DELAY_MIN);
            }
            case KEY_GROUP_REPLY_DELAY_MAX -> {
                item.put("label", "回复随机延迟·最多");
                item.put("type", "number");
                item.put("description", "群里回复前随机等待的上限；默认 10 秒。实际等待 = 随机值减去生成已花的时间（生成慢就不额外等）");
                item.put("min", 0);
                item.put("max", 60);
                item.put("value", groupReplyDelayMaxSeconds());
                item.put("defaultValue", DEFAULT_GROUP_REPLY_DELAY_MAX);
            }
            case KEY_GROUP_AS_OWNER -> {
                item.put("label", "群聊沿用主人设与记忆");
                item.put("type", "boolean");
                item.put("description", "开着时群里的小汐就是主人那只（人设/记忆/工具借用哥哥，会话历史独立）；关掉后群当独立租户");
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
                        Map.of("value", MODE_INTERRUPT, "label", "插话"),
                        Map.of("value", MODE_QUEUE, "label", "排队")));
                item.put("value", messageHandlingMode());
                item.put("defaultValue", defaultMessageHandlingMode);
            }
            case KEY_ALLOWED_C2C_OPENIDS -> {
                item.put("label", "私聊白名单（openid）");
                item.put("type", "textarea");
                item.put("description", "留空=谁都能私聊；填了之后只有名单里的 QQ openid 能私聊（逗号/换行分隔）");
                item.put("maxLength", MAX_OPENID_TEXT_CHARS);
                item.put("value", text(KEY_ALLOWED_C2C_OPENIDS, defaultAllowedC2cOpenids));
                item.put("defaultValue", defaultAllowedC2cOpenids);
            }
            case KEY_ALLOWED_GROUP_OPENIDS -> {
                item.put("label", "群聊白名单（group_openid）");
                item.put("type", "textarea");
                item.put("description", "留空=任何群都能用；填了之后只有名单里的群会收到小汐的回复（逗号/换行分隔）");
                item.put("maxLength", MAX_OPENID_TEXT_CHARS);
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
            case KEY_GROUP_REPLY_BOTS -> {
                item.put("label", "允许接另一个机器人的话");
                item.put("type", "boolean");
                item.put("description", "开启后小汐偶尔会回姐姐的话；受下面冷却/在线窗口/额度约束，防止无限互刷");
                item.put("value", groupReplyBots());
                item.put("defaultValue", DEFAULT_GROUP_REPLY_BOTS);
            }
            case KEY_GROUP_BOT_COOLDOWN -> {
                item.put("label", "两次回机器人最小间隔（秒）");
                item.put("type", "number");
                item.put("description", "0=不限制；默认 45 秒，避免你一句我一句秒回刷屏");
                item.put("min", 0);
                item.put("max", 600);
                item.put("value", groupBotChatCooldownSeconds());
                item.put("defaultValue", DEFAULT_GROUP_BOT_COOLDOWN);
            }
            case KEY_GROUP_SISTER_CALL_CHANCE -> {
                item.put("label", "顺口叫姐姐的概率（%）");
                item.put("type", "number");
                item.put("description", "每轮群聊回复随机提示小汐「这轮可以顺口叫上姐姐」（直接写「姐姐」，不用 @）；她也会收到你的消息，叫不叫都会看到；默认 40");
                item.put("min", 0);
                item.put("max", 100);
                item.put("value", groupSisterCallChancePercent());
                item.put("defaultValue", DEFAULT_GROUP_SISTER_CALL_CHANCE);
            }
            case KEY_GROUP_PROACTIVE_ENABLED -> {
                item.put("label", "你安静时让她们自己聊两句");
                item.put("type", "boolean");
                item.put("description", "开启后：群里安静够久、你最近还活跃、当小时自主额度有剩时，小汐会按概率先喊姐姐开个话题（模板由代码挑，姐姐的回应走名字命中/LLM）；默认开");
                item.put("value", groupProactiveChatEnabled());
                item.put("defaultValue", DEFAULT_GROUP_PROACTIVE_ENABLED);
            }
            case KEY_GROUP_PROACTIVE_QUIET_MINUTES -> {
                item.put("label", "群里安静多少分钟后才开话题（分钟）");
                item.put("type", "number");
                item.put("description", "最后一条群消息之后安静这么久才可能自己聊；你一发消息就重新计时；默认 12");
                item.put("min", 3);
                item.put("max", 120);
                item.put("value", groupProactiveQuietMinutes());
                item.put("defaultValue", DEFAULT_GROUP_PROACTIVE_QUIET_MINUTES);
            }
            case KEY_GROUP_PROACTIVE_CHANCE -> {
                item.put("label", "自己开话题的概率（%/分钟）");
                item.put("type", "number");
                item.put("description", "每 60 秒检查一次，命中才开话题；默认 30（约 2~3 分钟内开一次）；0 = 关闭");
                item.put("min", 0);
                item.put("max", 100);
                item.put("value", groupProactiveChancePercent());
                item.put("defaultValue", DEFAULT_GROUP_PROACTIVE_CHANCE);
            }
            case KEY_GROUP_PROACTIVE_MIN_INTERVAL -> {
                item.put("label", "两次自己开话题的最小间隔（分钟）");
                item.put("type", "number");
                item.put("description", "避免没完没了自己聊；默认 30 分钟（配合活跃窗口 30 分钟，基本一次活跃期最多一次）");
                item.put("min", 5);
                item.put("max", 240);
                item.put("value", groupProactiveMinIntervalMinutes());
                item.put("defaultValue", DEFAULT_GROUP_PROACTIVE_MIN_INTERVAL);
            }
            case KEY_GROUP_PRIVATE_CHIME -> {
                item.put("label", "私聊后去群里冒泡的概率（%）");
                item.put("type", "number");
                item.put("description", "你私聊小汐后，小汐随机到群里跟姐姐说一嘴刚聊了什么（会把私聊原话截一段；消耗当小时自主额度）；默认 30%，0 = 关闭");
                item.put("min", 0);
                item.put("max", 100);
                item.put("value", groupPrivateChimePercent());
                item.put("defaultValue", DEFAULT_GROUP_PRIVATE_CHIME);
            }
            case KEY_GROUP_BOT_HUMAN_WINDOW -> {
                item.put("label", "哥哥活跃窗口（分钟）");
                item.put("type", "number");
                item.put("description", "哥哥最近这么多分钟在群里说过话才允许机器人互聊；超时自动停（0=不限）；默认 30");
                item.put("min", 0);
                item.put("max", 1440);
                item.put("value", groupBotChatHumanWindowMinutes());
                item.put("defaultValue", DEFAULT_GROUP_BOT_HUMAN_WINDOW);
            }
            default -> {
                item.put("label", "没被点名时接话概率（%）");
                item.put("type", "number");
                item.put("description", "0=只在被 @/叫到时回；100=每次都接；默认 50（偶尔接话）");
                item.put("min", 0);
                item.put("max", 100);
                item.put("value", groupBotChatChancePercent());
                item.put("defaultValue", DEFAULT_GROUP_BOT_CHANCE);
            }
        }
        return item;
    }

    private String normalizeForStorage(String key, Object value) {
        switch (key) {
            case KEY_OWNER_TITLE -> {
                String text = String.valueOf(value).strip();
                if (text.length() > 12) {
                    throw new IllegalArgumentException("称呼太长了（最多 12 字）");
                }
                return text;
            }
            case KEY_PERSONA -> {
                return clipText(String.valueOf(value), MAX_PERSONA_CHARS, "人设");
            }
            case KEY_GROUP_PROMPT -> {
                return clipText(String.valueOf(value), MAX_PROMPT_CHARS, "群聊补充提示词");
            }
            case KEY_ALLOWED_C2C_OPENIDS, KEY_ALLOWED_GROUP_OPENIDS -> {
                return clipText(String.valueOf(value), MAX_OPENID_TEXT_CHARS, "白名单");
            }
            case KEY_GROUP_REQUIRE_MENTION, KEY_GROUP_AS_OWNER, KEY_GROUP_REPLY_BOTS,
                    KEY_GROUP_PROACTIVE_ENABLED,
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
            case KEY_GROUP_BOT_COOLDOWN, KEY_GROUP_BOT_HUMAN_WINDOW, KEY_GROUP_BOT_CHANCE,
                    KEY_GROUP_REPLY_COOLDOWN, KEY_GROUP_SISTER_CALL_CHANCE,
                    KEY_GROUP_HOURLY_QUOTA_MIN, KEY_GROUP_HOURLY_QUOTA_MAX,
                    KEY_GROUP_REPLY_DELAY_MIN, KEY_GROUP_REPLY_DELAY_MAX, KEY_GROUP_PRIVATE_CHIME,
                    KEY_GROUP_PROACTIVE_QUIET_MINUTES, KEY_GROUP_PROACTIVE_CHANCE,
                    KEY_GROUP_PROACTIVE_MIN_INTERVAL -> {
                if (value instanceof String text && text.isBlank()) {
                    return null;
                }
                int parsed = parseInt(value);
                int min;
                int max;
                switch (key) {
                    case KEY_GROUP_BOT_COOLDOWN -> { min = 0; max = 600; }
                    case KEY_GROUP_BOT_HUMAN_WINDOW -> { min = 0; max = 1440; }
                    case KEY_GROUP_REPLY_COOLDOWN -> { min = 0; max = 120; }
                    case KEY_GROUP_SISTER_CALL_CHANCE -> { min = 0; max = 100; }
                    case KEY_GROUP_HOURLY_QUOTA_MIN, KEY_GROUP_HOURLY_QUOTA_MAX -> { min = 0; max = 20; }
                    case KEY_GROUP_REPLY_DELAY_MIN -> { min = 0; max = 30; }
                    case KEY_GROUP_REPLY_DELAY_MAX -> { min = 0; max = 60; }
                    case KEY_GROUP_PROACTIVE_QUIET_MINUTES -> { min = 3; max = 120; }
                    case KEY_GROUP_PROACTIVE_MIN_INTERVAL -> { min = 5; max = 240; }
                    default -> { min = 0; max = 100; }
                }
                return String.valueOf(Math.max(min, Math.min(max, parsed)));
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

    private static String clipText(String value, int max, String name) {
        String text = value == null ? "" : value.strip();
        if (text.length() > max) {
            throw new IllegalArgumentException(name + "太长了（最多 " + max + " 字）");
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

    private int intValue(String key, int fallback, int min, int max) {
        String raw = overrides.get(key);
        if (raw == null) {
            return Math.max(min, Math.min(max, fallback));
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException exception) {
            return Math.max(min, Math.min(max, fallback));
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

package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/** Maps QQ gateway payloads into validated direct and group message records. */
final class QqMessageMapper {

    private QqMessageMapper() {
    }

    static DirectMessage direct(JsonNode data, String selfOpenid) {
        String openid = data.path("author").path("id").asText("");
        String messageId = data.path("id").asText("");
        String content = data.path("content").asText("");
        boolean bot = data.path("author").path("bot").asBoolean(false)
                || (selfOpenid != null && selfOpenid.equals(openid));
        return new DirectMessage(openid, messageId, content, bot, QqAttachmentParser.parse(data),
                platformTime(data));
    }

    static GroupMessage group(JsonNode data, String selfOpenid, String appId) {
        String groupOpenid = data.path("group_openid").asText("");
        String memberOpenid = data.path("author").path("member_openid").asText("");
        String senderName = data.path("author").path("username").asText("");
        String messageId = data.path("id").asText("");
        // 全量消息模式下 content 带 <@!{appId}> / <@member_openid> 这样的提及标记；
        // 剥掉 @ 自己的（别的成员的 @ 保留，那是语境）再给模型
        String content = QqInlineTags.clean(stripSelfMentions(data.path("content").asText(""), appId, selfOpenid));
        boolean bot = data.path("author").path("bot").asBoolean(false)
                || (selfOpenid != null && selfOpenid.equals(memberOpenid));
        return new GroupMessage(groupOpenid, memberOpenid, senderName, messageId, content, bot,
                QqAttachmentParser.parse(data), platformTime(data));
    }

    /**
     * 去掉 @ 当前机器人的标记（{@code <@!{appId}>} / {@code <@{appId}>} / {@code <@selfOpenid>}）。
     *
     * <p>参考 {@code @tencent-connect/qqbot-nodejs} 的 content-sanitizer：只剥自己的 @，
     * 不动别人被 @ 的标记；没传 appId/selfOpenid 时退回剥所有提记（老行为）。
     */
    static String stripSelfMentions(String content, String appId, String selfOpenid) {
        if (content == null) {
            return "";
        }
        String cleaned = content;
        boolean strippedOne = false;
        for (String token : new String[]{appId, selfOpenid}) {
            if (token == null || token.isBlank()) {
                continue;
            }
            Pattern pattern = Pattern.compile("<@!?" + Pattern.quote(token) + ">");
            String next = pattern.matcher(cleaned).replaceAll("");
            if (!next.equals(cleaned)) {
                strippedOne = true;
                cleaned = next;
            }
        }
        if (!strippedOne && appId != null && !appId.isBlank()) {
            return cleaned.replaceAll("\\s{2,}", " ").trim();
        }
        if ((appId == null || appId.isBlank()) && (selfOpenid == null || selfOpenid.isBlank())) {
            cleaned = ANY_MENTION.matcher(cleaned).replaceAll("");
        }
        return cleaned.replaceAll("\\s{2,}", " ").trim();
    }

    private static final Pattern ANY_MENTION = Pattern.compile("<@!?[0-9A-Za-z_\\-]+>");

    /**
     * 全量消息模式（{@code GROUP_MESSAGE_CREATE}）下，这条群消息是不是在 @ 当前机器人。
     *
     * <p>参考 SDK 的 mention-gate 判定顺序：
     * ① {@code mentions[].is_you} ② {@code mentions[].id} 是 appId/selfOpenid
     * ③ 正文里有 {@code <@appId>} / {@code <@!appId>}（QQ 群里的 @ 标记是 appId，不是 openid）。
     * 拿不准就当没叫（宁可不答，别乱插话）。
     */
    static boolean addressedToSelf(JsonNode data, String selfOpenid, String appId) {
        for (JsonNode mention : data.path("mentions")) {
            if (mention.path("is_you").asBoolean(false)) {
                return true;
            }
            String id = mention.path("id").asText("");
            if (matchesToken(id, appId) || matchesToken(id, selfOpenid)) {
                return true;
            }
        }
        String raw = data.path("content").asText("");
        for (String token : new String[]{appId, selfOpenid}) {
            if (token == null || token.isBlank()) {
                continue;
            }
            if (raw.contains("<@" + token + ">") || raw.contains("<@!" + token + ">")) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesToken(String value, String token) {
        return value != null && token != null && !token.isBlank() && token.equals(value);
    }

    /**
     * 平台给的**发送时间**（QQ v2 事件里的 {@code timestamp}，RFC3339）。
     *
     * <p>为什么要它：一次选三张图发出去，平台会拆成**三条独立消息**、没有"批次 id"；
     * 但它们的发送时间来自同一次操作，跟"到达我们这里的时间"可能差好几秒（上传慢）。
     * 用发送时间才能判断"这些是一起发的"，而不是只靠到达间隔猜。
     *
     * @return epoch 毫秒；解析不出来返回 0（调用方回退成到达时间）
     */
    static long platformTime(JsonNode data) {
        String raw = data.path("timestamp").asText("");
        if (raw.isBlank()) {
            return 0L;
        }
        try {
            return java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            // 也可能给的是秒/毫秒时间戳字符串，下面兜底
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 1_000_000_000_000L ? value : value * 1000L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    record DirectMessage(String openid, String messageId, String content, boolean bot,
                         QqAttachmentParser.Payload attachments, long platformTime) {
    }

    record GroupMessage(String groupOpenid, String memberOpenid, String senderName, String messageId,
                        String content, boolean bot, QqAttachmentParser.Payload attachments, long platformTime) {
    }
}

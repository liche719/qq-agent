package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * QQ 内联表情标签清洗（2026-12-15 增强：表情语义，参考 qqbot-nodejs 的 content-sanitizer）。
 *
 * <p>QQ 的入站文本里表情是内联标签：
 * <ul>
 *   <li>新格式 {@code <faceType=1,faceId="5",ext="eyJ0ZXh0Ijoi5rWB5rOqIn0=">}：ext 是 base64 的
 *       JSON，{@code text} 字段是表情名（如「流泪」）；</li>
 *   <li>老格式 {@code [<face,id=5/>]}：只有数字 id，用常用表情对照表转成 emoji；</li>
 *   <li>其它 {@code <face...>} / {@code <emoji...>} 未知标签：退回 {@code [表情]}。</li>
 * </ul>
 * 原来一律压成 {@code [表情]}，模型读不到情绪（用户连刷「流泪」和「微笑」在它眼里一样）。
 */
final class QqInlineTags {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern FACE_WITH_EXT =
            Pattern.compile("<faceType=\\d+,faceId=\"[^\"]*\",ext=\"([^\"]*)\">");
    private static final Pattern FACE_WITHOUT_EXT =
            Pattern.compile("<faceType=\\d+,faceId=\"[^\"]*\"[^>]*>");
    private static final Pattern LEGACY_FACE = Pattern.compile("\\[?<face,id=(\\d+)/?>\\]?");
    private static final Pattern ANY_FACE_TAG = Pattern.compile("<(?:face|emoji)[^>]{0,300}>");
    /** 连续重复的表情标记压成一个（用户连刷同一个表情） */
    private static final Pattern REPEATED_MARKER = Pattern.compile("(\\[表情\\]|【表情: [^】]+】)(?:\\s*\\1)+");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t]{2,}");

    /** 老格式 faceId → emoji（取自 qqbot-nodejs content-sanitizer 的常用对照表） */
    private static final Map<String, String> LEGACY_EMOJI = Map.ofEntries(
            Map.entry("0", "😊"), Map.entry("1", "😣"), Map.entry("2", "😍"), Map.entry("4", "😎"),
            Map.entry("5", "😭"), Map.entry("6", "😳"), Map.entry("7", "🤐"), Map.entry("8", "😴"),
            Map.entry("9", "😢"), Map.entry("10", "😰"), Map.entry("11", "😡"), Map.entry("12", "🤗"),
            Map.entry("13", "⭐"), Map.entry("14", "🌟"), Map.entry("15", "🌙"), Map.entry("16", "👍"),
            Map.entry("18", "✊"), Map.entry("21", "😊"), Map.entry("23", "😢"), Map.entry("25", "🤔"),
            Map.entry("26", "😱"), Map.entry("27", "😅"), Map.entry("28", "😁"), Map.entry("29", "🤮"),
            Map.entry("30", "💪"), Map.entry("32", "🎉"), Map.entry("33", "😤"), Map.entry("34", "😏"),
            Map.entry("35", "🥺"), Map.entry("49", "🐷"), Map.entry("53", "🎂"), Map.entry("60", "☕"),
            Map.entry("63", "🌹"), Map.entry("66", "❤️"), Map.entry("74", "🌞"), Map.entry("75", "🌛"),
            Map.entry("76", "👏"), Map.entry("78", "🤝"), Map.entry("79", "✌️"), Map.entry("85", "🎅"),
            Map.entry("89", "🍉"), Map.entry("96", "😓"), Map.entry("97", "😲"), Map.entry("100", "😂"),
            Map.entry("101", "😊"), Map.entry("104", "😭"), Map.entry("106", "😱"), Map.entry("109", "😘"),
            Map.entry("111", "🥰"));

    private QqInlineTags() {
    }

    static String clean(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = FACE_WITH_EXT.matcher(text).replaceAll(match -> faceFromExt(match.group(1)));
        cleaned = FACE_WITHOUT_EXT.matcher(cleaned).replaceAll("[表情]");
        cleaned = LEGACY_FACE.matcher(cleaned).replaceAll(match ->
                LEGACY_EMOJI.getOrDefault(match.group(1), "[表情]"));
        cleaned = ANY_FACE_TAG.matcher(cleaned).replaceAll("[表情]");
        cleaned = REPEATED_MARKER.matcher(cleaned).replaceAll("$1");
        cleaned = MULTI_SPACE.matcher(cleaned).replaceAll(" ");
        return cleaned.trim();
    }

    /** ext 是 base64 的 JSON（{"text":"流泪"}）；解不出来就退回 [表情]，绝不把乱码交给模型 */
    private static String faceFromExt(String ext) {
        if (ext == null || ext.isBlank()) {
            return "[表情]";
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(ext), StandardCharsets.UTF_8);
            JsonNode node = JSON.readTree(decoded);
            String name = node.path("text").asText("").trim();
            if (!name.isBlank()) {
                return "【表情: " + name + "】";
            }
        } catch (RuntimeException | java.io.IOException ignored) {
            // base64/JSON 坏掉时退回通用标记
        }
        return "[表情]";
    }
}

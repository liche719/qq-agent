package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * QQ 内联键盘（选择题按钮）的文案与结构（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 的
 * question-renderer/button-utils）。
 *
 * <p>格式要点：
 * <ul>
 *   <li>每行最多 2 个按钮；label 超过 10 个字截断补「…」；</li>
 *   <li>同一题的按钮共用一个 {@code group_id} → 单选互斥（点一个其余变灰），
 *       {@code click_limit=1} 防止重复点；</li>
 *   <li>{@code button_data} 是 JSON 字符串：{@code {"t":"choice","q":"<问题id>","i":<选项下标>}}，
 *       点击回调（INTERACTION_CREATE）里靠它找回是哪道题、选了哪项。</li>
 * </ul>
 */
final class QqChoices {

    static final int LABEL_MAX = 10;
    static final int BUTTONS_PER_ROW = 2;

    private QqChoices() {
    }

    /** 选择题正文：问题 + 编号选项 + 引导；文字回复编号也能答 */
    static String formatQuestion(String question, List<String> options) {
        StringBuilder sb = new StringBuilder();
        sb.append(question == null ? "" : question.strip());
        for (int i = 0; i < options.size(); i++) {
            sb.append('\n').append(i + 1).append(". ").append(options.get(i));
        }
        sb.append("\n\n点下方按钮选，或者直接回复编号/你的想法。");
        return sb.toString();
    }

    static String buttonLabel(String text) {
        String value = text == null ? "" : text.strip();
        return value.length() > LABEL_MAX ? value.substring(0, LABEL_MAX - 1) + "…" : value;
    }

    static String encodeButtonData(String questionId, int optionIndex) {
        return "{\"t\":\"choice\",\"q\":\"" + escape(questionId) + "\",\"i\":" + optionIndex + "}";
    }

    /** 解码 button_data；不认识/坏掉返回 null */
    static ChoiceClick decodeButtonData(ObjectMapper json, String raw) {
        if (json == null || raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = json.readTree(raw);
            if (!"choice".equals(node.path("t").asText(""))) {
                return null;
            }
            String questionId = node.path("q").asText("");
            int index = node.path("i").asInt(-1);
            if (questionId.isBlank() || index < 0) {
                return null;
            }
            return new ChoiceClick(questionId, index);
        } catch (Exception exception) {
            return null;
        }
    }

    static ObjectNode keyboard(ObjectMapper json, String questionId, List<String> options) {
        ObjectNode keyboard = json.createObjectNode();
        ObjectNode content = keyboard.putObject("content");
        ArrayNode rows = content.putArray("rows");
        String groupId = "q-" + questionId;
        for (int start = 0; start < options.size(); start += BUTTONS_PER_ROW) {
            ObjectNode row = rows.addObject();
            ArrayNode buttons = row.putArray("buttons");
            int end = Math.min(options.size(), start + BUTTONS_PER_ROW);
            for (int i = start; i < end; i++) {
                ObjectNode button = buttons.addObject();
                button.put("id", "q-" + questionId + "-opt-" + i);
                ObjectNode render = button.putObject("render_data");
                render.put("label", buttonLabel(options.get(i)));
                render.put("visited_label", "✓ 已选");
                render.put("style", 1);
                ObjectNode action = button.putObject("action");
                action.put("type", 1);
                action.putObject("permission").put("type", 2);
                action.put("click_limit", 1);
                action.put("data", encodeButtonData(questionId, i));
                button.put("group_id", groupId);
            }
        }
        return keyboard;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    record ChoiceClick(String questionId, int optionIndex) {
    }

    /** 测试用：选项列表 */
    static List<String> cleanOptions(List<String> raw) {
        List<String> cleaned = new ArrayList<>();
        if (raw != null) {
            for (String item : raw) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.strip());
                }
            }
        }
        return cleaned;
    }
}

package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** QQ 选择题按钮（2026-12-15）：文案、键盘结构、button_data 编解码。 */
class QqChoicesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void formatQuestionListsNumberedOptionsAndHint() {
        String text = QqChoices.formatQuestion("想喝什么", List.of("咖啡", "奶茶"));
        assertTrue(text.contains("想喝什么"));
        assertTrue(text.contains("1. 咖啡"));
        assertTrue(text.contains("2. 奶茶"));
        assertTrue(text.contains("点下方按钮"));
    }

    @Test
    void buttonLabelIsTruncatedToTenChars() {
        assertEquals("咖啡", QqChoices.buttonLabel(" 咖啡 "));
        assertEquals("一二三四五六七八九…", QqChoices.buttonLabel("一二三四五六七八九十甲"));
        assertEquals("一二三四五六七八九十", QqChoices.buttonLabel("一二三四五六七八九十"), "正好 10 字不截");
    }

    @Test
    void keyboardHasTwoButtonsPerRowAndMutexGroup() {
        JsonNode keyboard = QqChoices.keyboard(JSON, "q1", List.of("咖啡", "奶茶", "都行"));
        JsonNode rows = keyboard.path("content").path("rows");
        assertEquals(2, rows.size(), "3 个选项按每行 2 个排成 2 行");
        assertEquals(2, rows.get(0).path("buttons").size());
        assertEquals(1, rows.get(1).path("buttons").size());

        JsonNode first = rows.get(0).path("buttons").get(0);
        assertEquals("q-q1-opt-0", first.path("id").asText());
        assertEquals("咖啡", first.path("render_data").path("label").asText());
        assertEquals("✓ 已选", first.path("render_data").path("visited_label").asText());
        assertEquals(1, first.path("action").path("type").asInt());
        assertEquals(2, first.path("action").path("permission").path("type").asInt());
        assertEquals(1, first.path("action").path("click_limit").asInt());
        assertEquals("q-q1", first.path("group_id").asText(), "同题按钮共享分组→单选互斥");

        QqChoices.ChoiceClick click = QqChoices.decodeButtonData(JSON, first.path("action").path("data").asText());
        assertNotNull(click);
        assertEquals("q1", click.questionId());
        assertEquals(0, click.optionIndex());

        QqChoices.ChoiceClick second = QqChoices.decodeButtonData(JSON,
                rows.get(0).path("buttons").get(1).path("action").path("data").asText());
        assertNotNull(second);
        assertEquals(1, second.optionIndex());
    }

    @Test
    void decodeRejectsForeignOrBrokenButtonData() {
        assertNull(QqChoices.decodeButtonData(JSON, "not-json"));
        assertNull(QqChoices.decodeButtonData(JSON, "{\"t\":\"approval\",\"q\":\"x\",\"i\":0}"));
        assertNull(QqChoices.decodeButtonData(JSON, "{\"t\":\"choice\",\"q\":\"\",\"i\":0}"));
        assertNull(QqChoices.decodeButtonData(JSON, "{\"t\":\"choice\",\"q\":\"q1\",\"i\":-1}"));
        assertNull(QqChoices.decodeButtonData(JSON, null));
    }
}

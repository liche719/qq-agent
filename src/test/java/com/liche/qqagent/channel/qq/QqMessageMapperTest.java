package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 群消息解析（2026-12-15 补的单测，参照 qqbot-nodejs）：剥自己的 @、判定是不是在 @ 自己、昵称。 */
class QqMessageMapperTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APP_ID = "APP1";
    private static final String SELF = "SELF1";

    private static JsonNode node(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void groupContentStripsOnlySelfMentionAndKeepsSenderName() {
        QqMessageMapper.GroupMessage message = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"M1","username":"小明","bot":false},"id":"msg-1",
                 "content":"<@!APP1> 你好 <@M2>","timestamp":"2026-12-15T12:00:00+08:00"}
                """), SELF, APP_ID);
        assertEquals("G1", message.groupOpenid());
        assertEquals("M1", message.memberOpenid());
        assertEquals("小明", message.senderName());
        assertEquals("msg-1", message.messageId());
        assertEquals("你好 <@M2>", message.content(), "只剥 @ 自己的标记，别人的 @ 保留作语境");
        assertFalse(message.bot());
        assertTrue(message.platformTime() > 0);
    }

    @Test
    void groupBotFlagCoversOtherBotsAndSelfEcho() {
        QqMessageMapper.GroupMessage otherBot = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"BOT2","bot":true},"id":"m","content":"hi"}
                """), SELF, APP_ID);
        assertTrue(otherBot.bot());
        QqMessageMapper.GroupMessage echo = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"SELF1","bot":false},"id":"m","content":"hi"}
                """), SELF, APP_ID);
        assertTrue(echo.bot(), "自己的回显也要当 bot");
    }

    @Test
    void addressedToSelfRecognizesMentionSignals() {
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[{"id":"X","bot":false,"is_you":true}],"content":"<@X> 在吗"}
                """), SELF, APP_ID));
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[],"content":"<@!APP1> 在吗"}
                """), SELF, APP_ID), "QQ 群 @ 标记用的是 appId");
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[],"content":"<@SELF1> 在吗"}
                """), SELF, APP_ID));
        assertFalse(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[{"id":"M2","bot":false}],"content":"<@M2> 你看"}
                """), SELF, APP_ID));
    }

    @Test
    void stripSelfMentionsCollapsesExtraSpaces() {
        assertEquals("你好 世界", QqMessageMapper.stripSelfMentions("<@APP1>  你好   <@!APP1> 世界", APP_ID, SELF));
        assertEquals("", QqMessageMapper.stripSelfMentions(null, APP_ID, SELF));
    }
}

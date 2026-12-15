package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 群消息解析（2026-12-15 补的单测）：剥 @ 标记、判定是不是在 @ 自己、bot 标记。 */
class QqMessageMapperTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode node(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void groupContentStripsMentionTagsAndKeepsIds() {
        QqMessageMapper.GroupMessage message = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"M1","bot":false},"id":"msg-1",
                 "content":"<@BOT1> 你好 <@M2>","timestamp":"2026-12-15T12:00:00+08:00"}
                """), "BOT1");
        assertEquals("G1", message.groupOpenid());
        assertEquals("M1", message.memberOpenid());
        assertEquals("msg-1", message.messageId());
        assertEquals("你好", message.content());
        assertFalse(message.bot());
        assertTrue(message.platformTime() > 0);
    }

    @Test
    void groupBotFlagCoversOtherBotsAndSelfEcho() {
        QqMessageMapper.GroupMessage otherBot = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"BOT2","bot":true},"id":"m","content":"hi"}
                """), "BOT1");
        assertTrue(otherBot.bot());
        QqMessageMapper.GroupMessage echo = QqMessageMapper.group(node("""
                {"group_openid":"G1","author":{"member_openid":"BOT1","bot":false},"id":"m","content":"hi"}
                """), "BOT1");
        assertTrue(echo.bot(), "自己的回显也要当 bot");
    }

    @Test
    void addressedToSelfRecognizesMentionSignals() {
        String self = "BOT1";
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[{"id":"X","bot":false,"is_you":true}],"content":"<@X> 在吗"}
                """), self));
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[{"id":"BOT1","bot":true}],"content":"hello"}
                """), self));
        assertTrue(QqMessageMapper.addressedToSelf(node("""
                {"content":"<@BOT1> 在吗"}
                """), self));
        assertFalse(QqMessageMapper.addressedToSelf(node("""
                {"mentions":[{"id":"M2","bot":false}],"content":"<@M2> 你看"}
                """), self));
    }

    @Test
    void stripMentionsCollapsesExtraSpaces() {
        assertEquals("你好 世界", QqMessageMapper.stripMentions("<@A>  你好   <@B> 世界"));
        assertEquals("", QqMessageMapper.stripMentions(null));
    }
}

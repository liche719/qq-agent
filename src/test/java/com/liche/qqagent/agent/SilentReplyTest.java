package com.liche.qqagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SilentReplyTest {

    @Test
    void recognizesSilentMarkersOnly() {
        for (String text : new String[]{"[不回]", "【不回】", " [不回] ", "[不回]。", "[SILENT]", "[silent]", "[skip]", "（不回）"}) {
            assertTrue(SilentReply.isSilent(text), "应识别为不回：" + text);
        }
        for (String text : new String[]{"不回", "好呀", "我不回你消息了", "姐姐你看 [不回]", "[不回] 但是我想说", "", null}) {
            assertFalse(SilentReply.isSilent(text), "不该识别为不回：" + text);
        }
    }

    @Test
    void earlySendLooksForSilentMarker() {
        assertTrue(SilentReply.looksSilentPrefix("[不回]"));
        assertTrue(SilentReply.looksSilentPrefix("我想想… [不回"));
        assertFalse(SilentReply.looksSilentPrefix("姐姐你看，今天好安静呀。"));
    }
}

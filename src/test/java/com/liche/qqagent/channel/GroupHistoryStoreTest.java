package com.liche.qqagent.channel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupHistoryStoreTest {

    @Test
    void botSilentMarkerIsNotRecordedButHumanTextIs() {
        GroupHistoryStore store = new GroupHistoryStore();
        store.record("qq-group:G", "m1", "知夏", "[不回]", true);
        store.record("qq-group:G", "m2", "知夏", "【不回】", true);
        store.record("qq-group:G", "m3", "小汐", "[不回]", true);
        assertTrue(store.recent("qq-group:G", 10).isEmpty(), "机器人发的 [不回] 标记不进群历史");

        store.record("qq-group:G", "m4", "哥哥", "[不回]", false);
        store.record("qq-group:G", "m5", "知夏", "今晚吃什么", true);
        assertEquals(2, store.recent("qq-group:G", 10).size(), "人发的 [不回] 是真消息；正常机器人消息照记");
        assertFalse(store.recent("qq-group:G", 10).stream().anyMatch(line -> "[不回]".equals(line.content()) && line.bot()));
    }
}

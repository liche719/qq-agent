package com.liche.qqagent.channel;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 群聊历史缓冲（2026-12-15）：记所有群消息、按 msgId 去重、只回最近 N 条。 */
class GroupHistoryStoreTest {

    @Test
    void keepsRecentLinesOldestFirst() {
        GroupHistoryStore store = new GroupHistoryStore();
        store.record("qq-group:G1", "m1", "小明", "第一句", false);
        store.record("qq-group:G1", "m2", "姐妹", "第二句", true);
        store.record("qq-group:G1", "m3", "小明", "第三句", false);

        List<GroupHistoryStore.Line> recent = store.recent("qq-group:G1", 2);
        assertEquals(2, recent.size());
        assertEquals("m2", recent.get(0).messageId());
        assertEquals("m3", recent.get(1).messageId());
        assertTrue(recent.get(0).bot());
        assertEquals("姐妹", recent.get(0).speaker());
    }

    @Test
    void duplicateMessageAndBlankContentAreIgnored() {
        GroupHistoryStore store = new GroupHistoryStore();
        store.record("qq-group:G1", "m1", "小明", "你好", false);
        store.record("qq-group:G1", "m1", "小明", "你好", false);
        store.record("qq-group:G1", "m2", "小明", "   ", false);
        assertEquals(1, store.recent("qq-group:G1", 10).size());
    }

    @Test
    void groupsAreIsolatedAndCapIsEnforced() {
        GroupHistoryStore store = new GroupHistoryStore();
        for (int i = 0; i < 60; i++) {
            store.record("qq-group:G1", "m" + i, "小明", "话" + i, false);
        }
        store.record("qq-group:G2", "x1", "小红", "别群", false);

        List<GroupHistoryStore.Line> recent = store.recent("qq-group:G1", 100);
        assertEquals(50, recent.size());
        assertEquals("m10", recent.get(0).messageId());
        assertEquals("m59", recent.get(49).messageId());
        assertEquals(1, store.recent("qq-group:G2", 10).size());
        assertEquals(List.of(), store.recent("qq-group:G3", 10));
    }
}

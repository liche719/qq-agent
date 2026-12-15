package com.liche.qqagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 名字命中表（只作候选；真叫/只是提到由 LLM 判断） */
class GroupNamesTest {

    @Test
    void xiaoxiAliasesAndHomophonesAreDetected() {
        for (String text : new String[]{"小汐", "知汐", "妹妹", "笨鱼", "鲨鱼", "傻鱼", "啥鱼", "小鱼",
                "小溪", "小西", "小希", "小夕", "小熙", "小惜", "小曦", "知溪", "之汐", "汐汐",
                "小汐，你姐姐呢", "姐姐叫我妹妹"}) {
            assertTrue(GroupNames.xiaoxiNamed(text), "应命中：" + text);
        }
        assertFalse(GroupNames.xiaoxiNamed("今天天气不错"));
        assertFalse(GroupNames.xiaoxiNamed(""));
        assertFalse(GroupNames.xiaoxiNamed(null));
    }

    @Test
    void zhixiaAliasesAndSisterTermsAreDetected() {
        for (String text : new String[]{"知夏", "小夏", "夏夏", "知下", "知霞", "知侠",
                "姐姐", "姐姐，你看", "小汐，你姐姐呢", "你姐姐今天来吗"}) {
            assertTrue(GroupNames.zhixiaNamed(text), "应命中：" + text);
        }
        // 说别人的姐姐不算命中
        for (String text : new String[]{"我姐姐今天来我家", "他姐姐做的饭", "她姐姐也在", "我姐来了"}) {
            assertFalse(GroupNames.zhixiaNamed(text), "不该命中：" + text);
        }
        assertFalse(GroupNames.zhixiaNamed("小汐在吗"));
        assertFalse(GroupNames.zhixiaNamed(""));
    }
}

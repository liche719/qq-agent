package com.liche.qqagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 待答选择题（2026-12-15）：会话隔离、一次性认领、新题顶掉旧题。 */
class ChoicePromptServiceTest {

    @Test
    void registersAndClaimsOnce() {
        ChoicePromptService service = new ChoicePromptService();
        String qid = service.register("u1", "想喝什么", List.of("咖啡", "奶茶"));

        ChoicePromptService.Choice choice = service.claim("u1", qid, 1);
        assertNotNull(choice);
        assertEquals("想喝什么", choice.question());
        assertEquals("奶茶", choice.label());
        assertEquals(1, choice.index());
        assertNull(service.claim("u1", qid, 0), "同一题只能认领一次（重复点击忽略）");
        assertEquals(0, service.size());
    }

    @Test
    void wrongConversationOrBadIndexIsRejected() {
        ChoicePromptService service = new ChoicePromptService();
        String qid = service.register("u1", "选哪个", List.of("A", "B"));
        assertNull(service.claim("u2", qid, 0), "别的会话不能认领");
        assertNull(service.claim("u1", qid, 5), "越界下标拒绝");
        assertNull(service.claim("u1", qid, -1));
        assertEquals(1, service.size(), "被拒的认领不能让题作废");
        assertNotNull(service.claim("u1", qid, 0));
    }

    @Test
    void newQuestionSupersedesPreviousOneInSameConversation() {
        ChoicePromptService service = new ChoicePromptService();
        String first = service.register("u1", "第一题", List.of("A", "B"));
        String second = service.register("u1", "第二题", List.of("C", "D"));

        assertNull(service.claim("u1", first, 0), "旧题被顶掉，旧卡片再点应忽略");
        assertNotNull(service.claim("u1", second, 1));
        assertEquals(0, service.size());
    }

    @Test
    void removingPromptPreventsClaim() {
        ChoicePromptService service = new ChoicePromptService();
        String qid = service.register("u1", "问", List.of("A", "B"));
        service.remove(qid);
        assertNull(service.claim("u1", qid, 0));
    }

    @Test
    void newMessageInConversationCancelsPendingQuestion() {
        ChoicePromptService service = new ChoicePromptService();
        String qid = service.register("u1", "问", List.of("A", "B"));
        service.cancel("u1");
        assertNull(service.claim("u1", qid, 0), "新消息进来后旧卡片应作废");
        assertEquals(0, service.size());
    }
}

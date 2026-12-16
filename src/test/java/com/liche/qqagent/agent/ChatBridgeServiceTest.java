package com.liche.qqagent.agent;

import com.liche.qqagent.channel.GroupHistoryStore;
import com.liche.qqagent.channel.qq.QqChannel;
import com.liche.qqagent.config.AgentSettingsService;
import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.memory.ConversationMemoryService;
import com.liche.qqagent.tool.ToolBusinessResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatBridgeServiceTest {

    private static final String OWNER = "owner-1";
    private static final String GROUP = "qq-group:G1";
    private static final String GROUP_OPENID = "G1";

    private static ChatBridgeService bridge(QqChannel qq, AgentSettingsService settings,
                                           GroupHistoryStore history, ConversationMemoryService memory,
                                           ContextStore context, AlertProperties alerts) {
        @SuppressWarnings("unchecked")
        ObjectProvider<QqChannel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(qq);
        return new ChatBridgeService(alerts, settings, history, memory, context, provider);
    }

    private static AlertProperties alerts() {
        AlertProperties properties = new AlertProperties();
        properties.setQqOpenid(OWNER);
        return properties;
    }

    @Test
    void readFromPrivateShowsRecentGroupChat() {
        QqChannel qq = mock(QqChannel.class);
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.allowedGroupOpenids()).thenReturn(Set.of(GROUP_OPENID));
        GroupHistoryStore history = new GroupHistoryStore();
        history.record(GROUP, "m1", "yolo", "小汐在吗", false);
        history.record(GROUP, "m2", "知夏", "她好像在忙", true);
        history.record(GROUP, "m3", "知夏", "[不回]", true);
        ChatBridgeService bridge = bridge(qq, settings, history, mock(ConversationMemoryService.class),
                mock(ContextStore.class), alerts());

        ToolBusinessResult result = bridge.read(OWNER, null, 10);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("群里最近 2 条"), result.content());
        assertTrue(result.content().contains("哥哥：小汐在吗"), result.content());
        assertTrue(result.content().contains("知夏：她好像在忙"), result.content());
        assertFalse(result.content().contains("[不回]"), "旧的 [不回] 标记不该出现在记录里：" + result.content());
    }

    @Test
    void readFromGroupShowsRecentPrivateChat() {
        QqChannel qq = mock(QqChannel.class);
        AgentSettingsService settings = mock(AgentSettingsService.class);
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        when(memory.recentForContext(eq(OWNER), eq(10), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(new ContextTurn("user", "今晚吃什么"), new ContextTurn("assistant", "想吃鱼")));
        ChatBridgeService bridge = bridge(qq, settings, new GroupHistoryStore(), memory,
                mock(ContextStore.class), alerts());

        ToolBusinessResult result = bridge.read(GROUP, null, 10);

        assertTrue(result.successful(), result.content());
        assertTrue(result.content().contains("私聊最近 2 条"), result.content());
        assertTrue(result.content().contains("哥哥：今晚吃什么"), result.content());
        assertTrue(result.content().contains("小汐：想吃鱼"), result.content());
    }

    @Test
    void sendFromPrivatePostsToGroup() {
        QqChannel qq = mock(QqChannel.class);
        when(qq.sendBridgeMessage(eq(GROUP), anyString())).thenReturn(true);
        AgentSettingsService settings = mock(AgentSettingsService.class);
        when(settings.allowedGroupOpenids()).thenReturn(Set.of(GROUP_OPENID));
        ChatBridgeService bridge = bridge(qq, settings, new GroupHistoryStore(),
                mock(ConversationMemoryService.class), mock(ContextStore.class), alerts());

        ToolBusinessResult result = bridge.send(OWNER, "group", "姐姐，哥哥说今晚吃鱼");

        assertTrue(result.successful(), result.content());
        verify(qq).sendBridgeMessage(eq(GROUP), eq("姐姐，哥哥说今晚吃鱼"));
    }

    @Test
    void sendFromGroupPostsToPrivateAndRecordsHistory() {
        QqChannel qq = mock(QqChannel.class);
        when(qq.sendBridgeMessage(eq(OWNER), anyString())).thenReturn(true);
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        ContextStore context = mock(ContextStore.class);
        ChatBridgeService bridge = bridge(qq, mock(AgentSettingsService.class), new GroupHistoryStore(),
                memory, context, alerts());

        ToolBusinessResult result = bridge.send(GROUP, null, "哥哥，我悄悄跟你说");

        assertTrue(result.successful(), result.content());
        verify(qq).sendBridgeMessage(eq(OWNER), eq("哥哥，我悄悄跟你说"));
        verify(context).push(eq(OWNER), eq("assistant"), eq("哥哥，我悄悄跟你说"), anyList());
        verify(memory).record(eq(OWNER), eq("assistant"), anyString(), eq("哥哥，我悄悄跟你说"), anyList(), any());
    }

    @Test
    void rejectsInvalidSideAndBlankTextAndOutsider() {
        QqChannel qq = mock(QqChannel.class);
        ChatBridgeService bridge = bridge(qq, mock(AgentSettingsService.class), new GroupHistoryStore(),
                mock(ConversationMemoryService.class), mock(ContextStore.class), alerts());

        assertFalse(bridge.read(OWNER, "somewhere", 5).successful(), "不认识的 side 要拒绝");
        assertFalse(bridge.send(OWNER, "group", "   ").successful(), "空文本要拒绝");
        assertFalse(bridge.read("stranger", null, 5).successful(), "非机主会话不开放");
    }
}

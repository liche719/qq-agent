package com.liche.qqagent.agent;

import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.channel.GroupHistoryStore;
import com.liche.qqagent.channel.InboundMessage;
import com.liche.qqagent.channel.MessageIdempotency;
import com.liche.qqagent.command.CommandRegistry;
import com.liche.qqagent.config.AgentSettingsService;
import com.liche.qqagent.document.DocumentExtractionService;
import com.liche.qqagent.log.ConversationTraceLogger;
import com.liche.qqagent.media.MediaToolContextService;
import com.liche.qqagent.memory.ConversationMemoryService;
import com.liche.qqagent.memory.MemoryExtractionScheduler;
import com.liche.qqagent.tool.ToolStatusService;
import com.liche.qqagent.user.UserProfile;
import com.liche.qqagent.user.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 群聊编排（2026-12-15）：
 * 身份（人设/记忆/工具）借用机主，但**会话历史与回复目标**仍是群会话；
 * 群聊不调度记忆提取（不往主人记忆里写）。斜杠命令剥掉群成员前缀后按机主身份处理。
 */
class AgentOrchestratorGroupTest {

    private static final String GROUP = "qq-group:GROUP-1";
    private static final String OWNER = "owner-1";

    private static AgentOrchestrator orchestrator(MessageIdempotency idempotency, UserService userService,
                                                  CommandRegistry commands, ContextStore contextStore,
                                                  MemoryLoader memoryLoader, AgentLoop agentLoop,
                                                  MemoryExtractionScheduler extractionScheduler,
                                                  ChatChannel channel, MediaToolContextService mediaContext,
                                                  PerUserExecutors perUserExecutors,
                                                  ScheduledExecutorService batchScheduler) {
        AgentOrchestrator orchestrator = new AgentOrchestrator(idempotency, userService, perUserExecutors,
                commands, contextStore, memoryLoader, agentLoop,
                new InboundMessageBatcher(batchScheduler, 0), extractionScheduler,
                new ToolStatusService(List.of(channel)), mock(DocumentExtractionService.class), mediaContext,
                new ConversationTraceLogger(false, 100), List.of(channel),
                mock(ConversationMemoryService.class));
        orchestrator.setGroupIdentityResolver(new GroupIdentityResolver(
                alerts(OWNER), true));
        return orchestrator;
    }

    private static com.liche.qqagent.config.AlertProperties alerts(String owner) {
        com.liche.qqagent.config.AlertProperties properties = new com.liche.qqagent.config.AlertProperties();
        properties.setQqOpenid(owner);
        return properties;
    }

    @Test
    void groupTurnUsesOwnerIdentityButRepliesToTheGroupAndSkipsExtraction() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ContextStore contextStore = mock(ContextStore.class);
            MemoryLoader memoryLoader = mock(MemoryLoader.class);
            AgentLoop agentLoop = mock(AgentLoop.class);
            MemoryExtractionScheduler extractionScheduler = mock(MemoryExtractionScheduler.class);
            ChatChannel channel = mock(ChatChannel.class);
            MediaToolContextService mediaContext = mock(MediaToolContextService.class);

            UserProfile ownerProfile = new UserProfile(OWNER, "笨鱼人设");
            String groupContent = "【群成员 M1】在吗";
            when(idempotency.tryAcquire(GROUP, "message-a")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(userService.get(OWNER)).thenReturn(ownerProfile);
            when(commands.tryHandle(groupContent, OWNER)).thenReturn(Optional.empty());
            when(memoryLoader.load(OWNER, groupContent))
                    .thenReturn(new MemoryLoader.LoadedMemory("（核心记忆）", "（工作记忆）"));
            when(contextStore.getRecent(GROUP)).thenReturn(List.of());
            when(mediaContext.promptSection()).thenReturn("");
            when(agentLoop.chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"), anyString(), anyString(),
                    anyList(), anyString(), anyList(), anyList(), any())).thenReturn("在的");

            AgentOrchestrator orchestrator = orchestrator(idempotency, userService, commands, contextStore,
                    memoryLoader, agentLoop, extractionScheduler, channel, mediaContext, perUserExecutors,
                    batchScheduler);

            orchestrator.onInbound(InboundMessage.text("message-a", GROUP, groupContent, "qq", "qq"));

            verify(agentLoop, timeout(2_000)).chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"),
                    anyString(), anyString(), anyList(), anyString(), anyList(), anyList(), any());
            verify(memoryLoader).load(OWNER, groupContent);
            verify(userService, never()).get(GROUP);
            verify(channel, timeout(2_000)).sendTextReplyFrom("qq", GROUP, "message-a", "在的");
            verify(extractionScheduler, never()).schedule(anyString());
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }

    @Test
    void groupCommandStripsSpeakerPrefixAndUsesOwnerIdentity() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ChatChannel channel = mock(ChatChannel.class);
            when(idempotency.tryAcquire(GROUP, "message-b")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(commands.tryHandle("/help", OWNER)).thenReturn(Optional.of("可用指令"));

            AgentOrchestrator orchestrator = orchestrator(idempotency, userService, commands,
                    mock(ContextStore.class), mock(MemoryLoader.class), mock(AgentLoop.class),
                    mock(MemoryExtractionScheduler.class), channel, mock(MediaToolContextService.class),
                    perUserExecutors, batchScheduler);

            orchestrator.onInbound(InboundMessage.text("message-b", GROUP, "【群成员 M1】/help", "qq", "qq"));

            verify(channel, timeout(2_000)).sendTextReplyFrom("qq", GROUP, "message-b", "可用指令");
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }

    @Test
    void groupTurnFeedsRecentGroupHistoryToTheModelButCommandsStayClean() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ContextStore contextStore = mock(ContextStore.class);
            MemoryLoader memoryLoader = mock(MemoryLoader.class);
            AgentLoop agentLoop = mock(AgentLoop.class);
            MemoryExtractionScheduler extractionScheduler = mock(MemoryExtractionScheduler.class);
            ChatChannel channel = mock(ChatChannel.class);
            MediaToolContextService mediaContext = mock(MediaToolContextService.class);

            String groupContent = "【群成员 小明】在吗";
            UserProfile ownerProfile = new UserProfile(OWNER, "笨鱼人设");
            when(idempotency.tryAcquire(GROUP, "message-a")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(userService.get(OWNER)).thenReturn(ownerProfile);
            when(commands.tryHandle(groupContent, OWNER)).thenReturn(Optional.empty());
            when(memoryLoader.load(OWNER, groupContent))
                    .thenReturn(new MemoryLoader.LoadedMemory("（核心记忆）", "（工作记忆）"));
            when(contextStore.getRecent(GROUP)).thenReturn(List.of());
            when(mediaContext.promptSection()).thenReturn("");
            when(agentLoop.chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"), anyString(), anyString(),
                    anyList(), anyString(), anyList(), anyList(), any())).thenReturn("在的");

            GroupHistoryStore history = new GroupHistoryStore();
            history.record(GROUP, "old-1", "小明", "先去吃饭", false);
            history.record(GROUP, "old-2", "姐妹", "那我等你", true);
            history.record(GROUP, "message-a", "小明", "在吗", false);

            AgentOrchestrator orchestrator = orchestrator(idempotency, userService, commands, contextStore,
                    memoryLoader, agentLoop, extractionScheduler, channel, mediaContext, perUserExecutors,
                    batchScheduler);
            orchestrator.setGroupHistoryStore(history);

            orchestrator.onInbound(InboundMessage.text("message-a", GROUP, groupContent, "qq", "qq"));

            ArgumentCaptor<String> agentText = ArgumentCaptor.forClass(String.class);
            verify(agentLoop, timeout(2_000)).chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"),
                    anyString(), anyString(), anyList(), agentText.capture(), anyList(), anyList(), any());
            String prompt = agentText.getValue();
            assertTrue(prompt.contains("群里最近的对话"), prompt);
            assertTrue(prompt.contains("小明：先去吃饭"), prompt);
            assertTrue(prompt.contains("[机器人] 姐妹：那我等你"), prompt);
            assertTrue(prompt.contains("【现在是这个群里的新消息】"), prompt);
            assertTrue(prompt.endsWith(groupContent), prompt);
            // 当前这条已经在最后面单独给出，不再重复出现在背景里
            assertEquals(-1, prompt.indexOf("小明：在吗"), "当前消息不该重复进背景");
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }

    @Test
    void groupPromptIsAppendedOnlyForGroupChats() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ContextStore contextStore = mock(ContextStore.class);
            MemoryLoader memoryLoader = mock(MemoryLoader.class);
            AgentLoop agentLoop = mock(AgentLoop.class);
            MemoryExtractionScheduler extractionScheduler = mock(MemoryExtractionScheduler.class);
            ChatChannel channel = mock(ChatChannel.class);
            MediaToolContextService mediaContext = mock(MediaToolContextService.class);

            String groupContent = "【群成员 小明】在吗";
            when(idempotency.tryAcquire(GROUP, "message-a")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(userService.get(OWNER)).thenReturn(new UserProfile(OWNER, "笨鱼人设"));
            when(commands.tryHandle(groupContent, OWNER)).thenReturn(Optional.empty());
            when(memoryLoader.load(OWNER, groupContent))
                    .thenReturn(new MemoryLoader.LoadedMemory("（核心）", "（工作）"));
            when(contextStore.getRecent(GROUP)).thenReturn(List.of());
            when(mediaContext.promptSection()).thenReturn("");
            when(agentLoop.chat(eq(OWNER), eq("qq"), eq("qq"), anyString(), anyString(), anyString(),
                    anyList(), anyString(), anyList(), anyList(), any())).thenReturn("在的");

            AgentSettingsService settings = mock(AgentSettingsService.class);
            when(settings.groupPrompt()).thenReturn("群里还有一个姐姐机器人");
            when(settings.interruptEnabled()).thenReturn(true);
            when(settings.groupHistoryLimit()).thenReturn(10);

            AgentOrchestrator orchestrator = orchestrator(idempotency, userService, commands, contextStore,
                    memoryLoader, agentLoop, extractionScheduler, channel, mediaContext, perUserExecutors,
                    batchScheduler);
            orchestrator.setAgentSettingsService(settings);

            orchestrator.onInbound(InboundMessage.text("message-a", GROUP, groupContent, "qq", "qq"));

            ArgumentCaptor<String> persona = ArgumentCaptor.forClass(String.class);
            verify(agentLoop, timeout(2_000)).chat(eq(OWNER), eq("qq"), eq("qq"), persona.capture(),
                    anyString(), anyString(), anyList(), anyString(), anyList(), anyList(), any());
            assertTrue(persona.getValue().contains("笨鱼人设"), persona.getValue());
            assertTrue(persona.getValue().contains("群里还有一个姐姐机器人"), persona.getValue());
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }

    @Test
    void ownerPersonaSettingOverridesProfileForPrivateChats() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            String userId = OWNER;
            String content = "在吗";
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ContextStore contextStore = mock(ContextStore.class);
            MemoryLoader memoryLoader = mock(MemoryLoader.class);
            AgentLoop agentLoop = mock(AgentLoop.class);
            MemoryExtractionScheduler extractionScheduler = mock(MemoryExtractionScheduler.class);
            ChatChannel channel = mock(ChatChannel.class);
            MediaToolContextService mediaContext = mock(MediaToolContextService.class);

            when(idempotency.tryAcquire(userId, "message-d")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(userService.get(userId)).thenReturn(new UserProfile(userId, "档案里的旧人设"));
            when(commands.tryHandle(content, userId)).thenReturn(Optional.empty());
            when(memoryLoader.load(userId, content))
                    .thenReturn(new MemoryLoader.LoadedMemory("（核心）", "（工作）"));
            when(contextStore.getRecent(userId)).thenReturn(List.of());
            when(mediaContext.promptSection()).thenReturn("");
            when(agentLoop.chat(eq(userId), eq("qq"), eq("qq"), anyString(), anyString(), anyString(),
                    anyList(), anyString(), anyList(), anyList(), any())).thenReturn("在的");

            AgentSettingsService settings = mock(AgentSettingsService.class);
            when(settings.persona()).thenReturn("设置里的人设");
            when(settings.groupPrompt()).thenReturn("群里还有一个姐姐机器人");
            when(settings.interruptEnabled()).thenReturn(true);

            AgentOrchestrator orchestrator = orchestrator(idempotency, userService, commands, contextStore,
                    memoryLoader, agentLoop, extractionScheduler, channel, mediaContext, perUserExecutors,
                    batchScheduler);
            orchestrator.setAgentSettingsService(settings);

            orchestrator.onInbound(InboundMessage.text("message-d", userId, content, "qq", "qq"));

            ArgumentCaptor<String> persona = ArgumentCaptor.forClass(String.class);
            verify(agentLoop, timeout(2_000)).chat(eq(userId), eq("qq"), eq("qq"), persona.capture(),
                    anyString(), anyString(), anyList(), anyString(), anyList(), anyList(), any());
            assertEquals("设置里的人设", persona.getValue(), "机主私聊用人设设置项（不再有单独的私聊补充提示词）");
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }

    @Test
    void groupTurnCanChooseNotToReplyWithSilentMarker() {
        ScheduledExecutorService batchScheduler = Executors.newSingleThreadScheduledExecutor();
        PerUserExecutors perUserExecutors = new PerUserExecutors(1, 10, 1);
        try {
            MessageIdempotency idempotency = mock(MessageIdempotency.class);
            UserService userService = mock(UserService.class);
            CommandRegistry commands = mock(CommandRegistry.class);
            ContextStore contextStore = mock(ContextStore.class);
            MemoryLoader memoryLoader = mock(MemoryLoader.class);
            AgentLoop agentLoop = mock(AgentLoop.class);
            MemoryExtractionScheduler extractionScheduler = mock(MemoryExtractionScheduler.class);
            ChatChannel channel = mock(ChatChannel.class);
            MediaToolContextService mediaContext = mock(MediaToolContextService.class);
            ConversationMemoryService conversationMemory = mock(ConversationMemoryService.class);

            String groupContent = "【群成员 M1】你们先聊";
            when(idempotency.tryAcquire(GROUP, "message-silent")).thenReturn(true);
            when(channel.channel()).thenReturn("qq");
            when(userService.get(OWNER)).thenReturn(new UserProfile(OWNER, "笨鱼人设"));
            when(commands.tryHandle(groupContent, OWNER)).thenReturn(Optional.empty());
            when(memoryLoader.load(OWNER, groupContent))
                    .thenReturn(new MemoryLoader.LoadedMemory("（核心记忆）", "（工作记忆）"));
            when(contextStore.getRecent(GROUP)).thenReturn(List.of());
            when(mediaContext.promptSection()).thenReturn("");
            when(agentLoop.chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"), anyString(), anyString(),
                    anyList(), anyString(), anyList(), anyList(), any())).thenReturn("[不回]");

            AgentOrchestrator orchestrator = new AgentOrchestrator(idempotency, userService, perUserExecutors,
                    commands, contextStore, memoryLoader, agentLoop,
                    new InboundMessageBatcher(batchScheduler, 0), extractionScheduler,
                    new ToolStatusService(List.of(channel)), mock(DocumentExtractionService.class), mediaContext,
                    new ConversationTraceLogger(false, 100), List.of(channel), conversationMemory);
            orchestrator.setGroupIdentityResolver(new GroupIdentityResolver(alerts(OWNER), true));

            orchestrator.onInbound(InboundMessage.text("message-silent", GROUP, groupContent, "qq", "qq"));

            verify(agentLoop, timeout(2_000)).chat(eq(OWNER), eq("qq"), eq("qq"), eq("笨鱼人设"),
                    anyString(), anyString(), anyList(), anyString(), anyList(), anyList(), any());
            verify(channel, never()).sendTextReplyFrom(eq("qq"), eq(GROUP), eq("message-silent"), anyString());
            // 用户消息仍进上下文；[不回] 不写助手记忆
            verify(contextStore).push(eq(GROUP), eq("user"), anyString(), anyList());
            verify(contextStore, never()).push(eq(GROUP), eq("assistant"), anyString(), anyList());
            verify(conversationMemory).record(eq(GROUP), eq("user"), anyString(), anyString(), anyList(), any());
            verify(conversationMemory, never()).record(eq(GROUP), eq("assistant"), anyString(), anyString(), anyList(), any());
        } finally {
            perUserExecutors.shutdown();
            batchScheduler.shutdownNow();
        }
    }
}

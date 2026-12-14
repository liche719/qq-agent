package com.liche.qqagent.schedule;

import com.liche.qqagent.agent.AgentOrchestrator;
import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.channel.InboundMessage;
import com.liche.qqagent.log.UserLogService;
import com.liche.qqagent.user.UserProfile;
import com.liche.qqagent.user.UserProfileRepository;
import org.junit.jupiter.api.Test;
import org.quartz.Scheduler;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定时任务执行结果与失败通知（2026-12-15）。
 *
 * <p>这类任务在后台线程跑，execute 的返回值用户看不到——所以"失败时有没有主动发消息"
 * 是真实体验的一部分。补测试时发现通用异常分支只写库不通知，已一并修掉。
 */
class ScheduledTaskServiceTest {

    private static ScheduledTask task() {
        ScheduledTask task = new ScheduledTask();
        task.setId(9L);
        task.setUserId("u1");
        task.setTitle("每天天气");
        task.setInstruction("查一下今天的天气");
        task.setCron("0 0 8 * * ?");
        task.setEnabled(true);
        task.setStatus(ScheduledTask.STATUS_IDLE);
        task.setRunCount(0);
        return task;
    }

    private static UserProfile profile() {
        UserProfile profile = new UserProfile();
        profile.setUserId("u1");
        profile.setLastChannel("qq");
        profile.setLastBotId("bot1");
        return profile;
    }

    @Test
    void successfulRunSendsResultAndPersistsSuccess() {
        ScheduledTaskRepository repository = mock(ScheduledTaskRepository.class);
        ScheduledTaskParseService parseService = mock(ScheduledTaskParseService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentOrchestrator> provider = mock(ObjectProvider.class);
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        ChatChannel channel = mock(ChatChannel.class);
        when(channel.channel()).thenReturn("qq");
        when(channel.supportsProactiveCare("u1")).thenReturn(true);
        UserProfileRepository profileRepository = mock(UserProfileRepository.class);
        when(profileRepository.findById("u1")).thenReturn(Optional.of(profile()));
        Scheduler scheduler = mock(Scheduler.class);
        ScheduledTask task = task();
        when(repository.findById(9L)).thenReturn(Optional.of(task));
        when(provider.getIfAvailable()).thenReturn(orchestrator);
        when(orchestrator.onInboundSync(any(InboundMessage.class))).thenReturn("今天广州晴，26 度。");
        when(repository.updateRunResult(anyLong(), anyString(), any(), any(), any(),
                anyInt(), any(), any())).thenReturn(1);
        ScheduledTaskService service = new ScheduledTaskService(repository, parseService, provider,
                List.of(channel), profileRepository, mock(UserLogService.class), scheduler,
                true, 10, 2000, "Asia/Shanghai");

        String result = service.execute(task, true);

        assertTrue(result.contains("已执行"));
        assertEquals(ScheduledTask.STATUS_SUCCESS, task.getStatus());
        assertTrue(task.getLastResult().contains("今天广州晴"), "结果要写回 lastResult");
        verify(channel).sendTextFrom(eq("bot1"), eq("u1"), contains("今天广州晴"));
    }

    @Test
    void genericFailureNotifiesUserInsteadOfSilentlyFailing() {
        ScheduledTaskRepository repository = mock(ScheduledTaskRepository.class);
        ScheduledTaskParseService parseService = mock(ScheduledTaskParseService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentOrchestrator> provider = mock(ObjectProvider.class);
        ChatChannel channel = mock(ChatChannel.class);
        when(channel.channel()).thenReturn("qq");
        when(channel.supportsProactiveCare("u1")).thenReturn(true);
        UserProfileRepository profileRepository = mock(UserProfileRepository.class);
        when(profileRepository.findById("u1")).thenReturn(Optional.of(profile()));
        Scheduler scheduler = mock(Scheduler.class);
        ScheduledTask task = task();
        when(repository.findById(9L)).thenReturn(Optional.of(task));
        when(provider.getIfAvailable()).thenReturn(null); // Agent 运行时不可用 → 抛异常
        ScheduledTaskService service = new ScheduledTaskService(repository, parseService, provider,
                List.of(channel), profileRepository, mock(UserLogService.class), scheduler,
                true, 10, 2000, "Asia/Shanghai");

        String result = service.execute(task, true);

        assertTrue(result.contains("执行失败"));
        verify(channel).sendTextFrom(eq("bot1"), eq("u1"), contains("这次没执行成"));
    }

    @Test
    void cannedRefusalIsTreatedAsFailureAndNotifiesUser() {
        ScheduledTaskRepository repository = mock(ScheduledTaskRepository.class);
        ScheduledTaskParseService parseService = mock(ScheduledTaskParseService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentOrchestrator> provider = mock(ObjectProvider.class);
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        ChatChannel channel = mock(ChatChannel.class);
        when(channel.channel()).thenReturn("qq");
        when(channel.supportsProactiveCare("u1")).thenReturn(true);
        UserProfileRepository profileRepository = mock(UserProfileRepository.class);
        when(profileRepository.findById("u1")).thenReturn(Optional.of(profile()));
        Scheduler scheduler = mock(Scheduler.class);
        ScheduledTask task = task();
        when(repository.findById(9L)).thenReturn(Optional.of(task));
        when(provider.getIfAvailable()).thenReturn(orchestrator);
        when(orchestrator.onInboundSync(any(InboundMessage.class)))
                .thenReturn("你好，这个问题我无法回答。");
        ScheduledTaskService service = new ScheduledTaskService(repository, parseService, provider,
                List.of(channel), profileRepository, mock(UserLogService.class), scheduler,
                true, 10, 2000, "Asia/Shanghai");

        String result = service.execute(task, true);

        assertTrue(result.contains("执行失败"));
        verify(channel).sendTextFrom(eq("bot1"), eq("u1"), contains("上游模型异常"));
    }
}

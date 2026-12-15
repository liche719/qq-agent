package com.liche.qqagent.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 记忆周报定时任务（2026-12-15）：每周日 20:00（可配 {@code memory.weekly-report-cron}）生成并投递。
 * 逻辑全在 {@link MemoryWeeklyService#weeklyRun()}，这里只负责触发。
 */
@Component
public class MemoryWeeklyJob {

    private static final Logger log = LoggerFactory.getLogger(MemoryWeeklyJob.class);

    private final MemoryWeeklyService weeklyService;

    public MemoryWeeklyJob(MemoryWeeklyService weeklyService) {
        this.weeklyService = weeklyService;
    }

    @Scheduled(cron = "${memory.weekly-report-cron:0 0 20 * * SUN}")
    public void tick() {
        try {
            weeklyService.weeklyRun();
        } catch (RuntimeException exception) {
            log.warn("记忆周报任务异常：{}", exception.getMessage());
        }
    }
}

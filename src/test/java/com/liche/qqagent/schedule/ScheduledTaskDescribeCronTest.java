package com.liche.qqagent.schedule;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Cron → 人话（2026-12-15 补的单测 + 中文星期/间隔渲染）。
 *
 * <p>这段文案直接出现在确认语和定时任务列表里；旧版会输出
 * "每天 09:00，限 MON,WED,FRI"、"每天 09:00，日 每3天写法" 这种半英文半中文。
 */
class ScheduledTaskDescribeCronTest {

    @Test
    void emptyCronMeansUnset() {
        assertEquals("（未设置）", ScheduledTaskService.describeCron(null));
        assertEquals("（未设置）", ScheduledTaskService.describeCron("  "));
    }

    @Test
    void dailyFixedTime() {
        assertEquals("每天 09:00", ScheduledTaskService.describeCron("0 0 9 * * ?"));
        assertEquals("每天 07:30", ScheduledTaskService.describeCron("0 30 7 * * ?"));
        // 5 段（漏了秒位）时归一化补 0，再按 6 段渲染
        assertEquals("每天 09:00", ScheduledTaskService.describeCron("0 9 * * ?"));
    }

    @Test
    void weekDaysAreRenderedInChinese() {
        assertEquals("每周一 08:00", ScheduledTaskService.describeCron("0 0 8 ? * MON"));
        assertEquals("每周一、周三、周五 09:00",
                ScheduledTaskService.describeCron("0 0 9 ? * MON,WED,FRI"));
        assertEquals("每周一至周五 09:00", ScheduledTaskService.describeCron("0 0 9 ? * MON-FRI"));
        assertEquals("每周一 09:00", ScheduledTaskService.describeCron("0 0 9 ? * 2"));
    }

    @Test
    void dayIntervalsAndLastDay() {
        assertEquals("每 3 天 09:00", ScheduledTaskService.describeCron("0 0 9 */3 * ?"));
        assertEquals("每月 15 日 09:00", ScheduledTaskService.describeCron("0 0 9 15 * ?"));
        assertEquals("每月最后一天 09:00", ScheduledTaskService.describeCron("0 0 9 L * ?"));
    }

    @Test
    void minuteAndHourIntervals() {
        assertEquals("每 5 分钟", ScheduledTaskService.describeCron("0 */5 * * * ?"));
        assertEquals("每小时的第 0 分", ScheduledTaskService.describeCron("0 0 * * * ?"));
        assertEquals("每 2 小时（第 0 分）", ScheduledTaskService.describeCron("0 0 */2 * * ?"));
    }

    @Test
    void monthRestrictionIsRendered() {
        assertEquals("每月 1 日 09:00，1 月", ScheduledTaskService.describeCron("0 0 9 1 1 ?"));
        assertEquals("每天 09:00，1 月", ScheduledTaskService.describeCron("0 0 9 * 1 ?"));
    }

    @Test
    void unknownFormsFallBackToTheRawCron() {
        assertEquals("0 0 9 ? * FOO", ScheduledTaskService.describeCron("0 0 9 ? * FOO"));
        assertEquals("0 0 9 1W * ?", ScheduledTaskService.describeCron("0 0 9 1W * ?"));
    }
}

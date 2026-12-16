package com.liche.qqagent.tool;

import com.liche.qqagent.agent.TurnProgress;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

/**
 * 让它在干活途中**随口说一句**（2026-10-20 加）。
 *
 * <p>用户的原话：「可以先回复我一句，然后再去找，甚至找的半路途中也可以给我发消息／汇报进度」。
 *
 * <p>为什么不是"把回复拆成几段发"：那样是**排版问题**；这里要的是**时间问题**——
 * 一个要翻十个网页、读几个视频的活儿，十几二十秒里它一声不吭，用户会以为死了。
 * 说一句"行，我去翻翻"，再继续跑，观感完全不同。
 *
 * <p>所以这个工具只在**长活儿**里值得调：要调两个以上工具、或者明显要等十几秒的时候。
 * 一问一答的闲聊、查个天气、记个提醒，本来就快，说了反而啰嗦。
 */
@Component
public class SayTool implements AgentToolProvider {

    /**
     * 2026-12-16：sayToUser 要同步调 QQ 发消息接口（外部网络动作）——实测 QQ API 抖动时 15.5 秒才返回，
     * 被 FAST 的 15 秒超时误判成"结果未确认"（消息其实已发出，模型又补发一遍）。
     * 改成 EXTERNAL_ACTION（60 秒超时），别把慢网络当成工具坏了。
     */
    @Tool(value = "干活途中先说一句（不中止任务）。**搜资料、读网页、看视频这类要干十几秒的多步活，开始前就先说一句短的**（如「行，我去查一下」），别先闷头调搜索；中途有阶段性结果可以补一句，一轮最多 2 次。一问一答、闲聊、查天气、记提醒这种快活**别用**。")
    /** 发出去的话撤不回来：失败重试会让用户看到两遍同一句（2026-10-28 补） */
    @com.liche.qqagent.tool.NonIdempotentTool
    @com.liche.qqagent.tool.ToolExecutionPolicy(value = com.liche.qqagent.tool.ToolExecutionClass.EXTERNAL_ACTION,
            hasSideEffect = true, retryable = false, allowParallel = false)
    public ToolBusinessResult sayToUser(
            @P("要说给他听的那句话，像平时聊天，别超过 60 字") String text) {
        String outcome = TurnProgress.emit(text);
        boolean ok = outcome.startsWith("已经发出去");
        return ok ? ToolBusinessResult.success(outcome) : ToolBusinessResult.failure(outcome);
    }
}

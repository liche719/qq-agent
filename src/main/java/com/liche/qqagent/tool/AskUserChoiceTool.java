package com.liche.qqagent.tool;

import com.liche.qqagent.agent.TurnProgress;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 带按钮的选择题（2026-12-15 加，参考 {@code @tencent-connect/dsh-qqbot} 的 ask_user_question）。
 *
 * <p>为什么要有：文字里列 A/B/C 让用户回编号，容易看漏也容易答歪；QQ 的内联按钮点一下就答了。
 *
 * <p>不阻塞这一轮：发完题目后模型简短收尾，用户点按钮（或回编号/文字）会作为**下一条用户消息**
 * 继续一轮。这样不用在工具线程里傻等（我们的工具线程有超时，也不该挂起用户会话）。
 */
@Component
public class AskUserChoiceTool implements AgentToolProvider {

    private static final int MAX_OPTIONS = 6;

    @Tool(value = "需要他在几个选项里做选择时，发一道**带按钮的选择题**（比长段文字更适合选）。"
            + "问题一句话（≤40 字）；选项用 | 分隔，2~6 个，每个尽量 ≤10 字。"
            + "发完这一轮简短收尾即可（比如「你点一下或者回我数字都行」），别在正文里重复列选项；"
            + "他点按钮或回编号/文字后你来接着办。")
    @ToolExecutionPolicy(ToolExecutionClass.FAST)
    @NonIdempotentTool
    public ToolBusinessResult askUserChoice(
            @P("问题（一句话，不超过 40 字）") String question,
            @P("选项，用 | 分隔，例如：咖啡|奶茶|都行（2~6 个）") String options) {
        String cleanedQuestion = question == null ? "" : question.strip();
        if (cleanedQuestion.isBlank()) {
            return ToolBusinessResult.failure("问题不能为空。");
        }
        if (cleanedQuestion.length() > 60) {
            cleanedQuestion = cleanedQuestion.substring(0, 59) + "…";
        }
        List<String> items = new ArrayList<>();
        if (options != null) {
            for (String part : options.split("[|｜]")) {
                String item = part.strip();
                if (!item.isEmpty()) {
                    items.add(item);
                }
            }
        }
        if (items.size() < 2) {
            return ToolBusinessResult.failure("至少要给两个选项（用 | 分隔，例如：咖啡|奶茶）。");
        }
        if (items.size() > MAX_OPTIONS) {
            items = new ArrayList<>(items.subList(0, MAX_OPTIONS));
        }
        List<String> cleaned = new ArrayList<>();
        for (String item : items) {
            cleaned.add(item.length() > 12 ? item.substring(0, 11) + "…" : item);
        }
        String outcome = TurnProgress.askUser(cleanedQuestion, cleaned);
        boolean ok = outcome.startsWith("已经把带按钮的问题发给他");
        return ok ? ToolBusinessResult.success(outcome) : ToolBusinessResult.failure(outcome);
    }
}

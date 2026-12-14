package com.liche.qqagent.agent;

import com.liche.qqagent.config.AgentPolicyProperties;
import com.liche.qqagent.tool.ToolExecutionOutcome;
import com.liche.qqagent.tool.ToolExecutionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 工具结果的“最后一公里”格式化（2026-12-15 从 {@code AgentLoop} 拆出）。
 *
 * <p>模型把正文写完之后，程序还会对回复做几道机械加工：挂工具尾注、挂搜索来源、
 * 裁掉模型自己写的“参考来源/调用工具”披露行、拼工具失败提示。
 * 这些**全是纯函数**（只有失败提示的 WARN 日志是副作用），不依赖 loop 状态，
 * 拆出来后回复格式的回归可以直接单测，也不用在 1600 行的 AgentLoop 里翻。
 */
final class ToolReplyFormatting {

    private static final Logger log = LoggerFactory.getLogger(ToolReplyFormatting.class);

    /** 语音工具的注册名：它发完就算“话已经说了”（不挂工具尾注） */
    private static final String VOICE_TOOL = "sendVoice";

    /**
     * 这两个不算“工具调用”，不显示在进度条和尾注里（2026-10-22 用户要求）：
     * {@code sayToUser} 是“先说一句”（本来就是说话），{@code sendVoice} 是发语音（本身就是回复）。
     */
    static final Set<String> SILENT_TOOLS = Set.of(VOICE_TOOL, "sayToUser");

    /** 披露标题下面的列表项（- xxx / * xxx / 1. xxx）；跟着标题一起删（2026-12-12） */
    private static final Pattern MODEL_TOOL_DISCLOSURE_ITEM = Pattern.compile("^(?:[-*•+]|\\d+[.)])\\s+.*");

    private static final Pattern MODEL_TOOL_DISCLOSURE_LINE = Pattern.compile(
            "^(?:>\\s*)?(?:#{1,6}\\s*)?(?:[_*`]{1,3}\\s*)?(?:【\\s*)?(?:工具调用(?:说明|详情|情况)?|调用工具)(?:\\s*】)?(?:[_*`]{1,3})?(?:\\s*[:：].*)?\\s*$",
            Pattern.CASE_INSENSITIVE);

    private ToolReplyFormatting() {
    }

    static String appendToolFooter(String reply, Set<String> invokedTools) {
        return appendToolFooter(reply, invokedTools, AgentPolicyProperties.defaultToolDisplayNames());
    }

    static String appendToolFooter(String reply, Set<String> invokedTools, Map<String, String> displayNames) {
        if (reply == null || reply.isBlank() || invokedTools == null || invokedTools.isEmpty()) {
            return reply;
        }
        List<String> names = invokedTools.stream()
                // 语音本身就是一条回复，再挂「调用工具：发语音」很怪（2026-10-21 用户要求）
                .filter(name -> !SILENT_TOOLS.contains(name))
                .map(name -> displayNames == null ? name : displayNames.getOrDefault(name, name))
                .toList();
        if (names.isEmpty()) {
            return reply;
        }
        return reply.stripTrailing() + "\n\n> _调用工具：" + String.join("、", names) + "_";
    }

    /**
     * 把搜索工具结果里的"标题 + 链接"（由 {@code SearchTool.SOURCE_MARK} 标记）整理成
     * 回复结尾的参考来源。由程序统一附加，不依赖模型是否记得写来源。
     */
    static String appendSearchSources(String reply, Map<String, ToolExecutionOutcome> toolResults) {
        return ReplySources.append(reply, toolResults);
    }

    /**
     * 裁掉模型自己写的「参考来源」块（2026-10-22）。
     *
     * <p>规则 14 让它别自己列来源，但它偶尔还是会抄一份——于是同一条回复里出现两个
     * 「> _参考来源_」块（18:14 那条就是：模型 6 条 + 程序 5 条）。这里只裁**末尾那段纯引用块**：
     * 从最后一个标记开始，后面每一行都以 {@code >} 开头才认为是块，正文里的引用不受影响。
     */
    static String stripEmbeddedSources(String reply) {
        return ReplySources.stripEmbedded(reply);
    }

    static String appendToolFailureNotice(String reply, Map<String, ToolExecutionOutcome> failedTools) {
        return appendToolFailureNotice(reply, failedTools, AgentPolicyProperties.defaultToolDisplayNames());
    }

    static String appendToolFailureNotice(String reply, Map<String, ToolExecutionOutcome> failedTools,
                                          Map<String, String> displayNames) {
        return appendToolFailureNotice(reply, failedTools, displayNames, true);
    }

    /**
     * 失败详情拼给用户看的那段（{@code ⚠️ 工具调用未完成：…}）。
     *
     * <p>2026-09-14：默认**不再拼进回复**（{@code agent.tool-failure-notice.enabled=false}），只打 WARN 日志。
     * 理由：实测用户会把这行读成"这机器人连工具都跑不明白"，而模型在正文里本来就会自然说明"这个文件读不出来"；
     * 程序再追加一段内部状态既重复又难看。要恢复旧行为把开关设成 true 即可。
     */
    static String appendToolFailureNotice(String reply, Map<String, ToolExecutionOutcome> failedTools,
                                          Map<String, String> displayNames, boolean appendToReply) {
        if (reply == null || reply.isBlank() || failedTools == null || failedTools.isEmpty()) {
            return reply;
        }
        Map<String, String> names = displayNames == null
                ? AgentPolicyProperties.defaultToolDisplayNames() : displayNames;
        StringBuilder notice = new StringBuilder("⚠️ 工具调用未完成：");
        boolean hasDetails = false;
        for (Map.Entry<String, ToolExecutionOutcome> entry : failedTools.entrySet()) {
            ToolExecutionOutcome outcome = entry.getValue();
            if (outcome == null || outcome.successful()) {
                continue;
            }
            // 「需要用户补充信息」不是未完成：工具在正常等用户回话，不该进"工具调用未完成"的留痕。
            if (outcome.status() == ToolExecutionStatus.NEEDS_INPUT) {
                continue;
            }
            if (hasDetails) {
                notice.append("；");
            }
            // null 不等于"没有中文名"：调用方传 null 时退回默认映射，否则用户会看到
            // readWebPage 这种内部名字（2026-12-12 修：和两参重载的语义统一）
            String displayName = names.getOrDefault(entry.getKey(), entry.getKey());
            notice.append(displayName);
            if (outcome.status() == ToolExecutionStatus.PARTIALLY_SUCCEEDED) {
                notice.append("部分完成");
            } else if (outcome.status() == ToolExecutionStatus.UNKNOWN_RESULT) {
                notice.append("结果无法确认");
            } else if (outcome.attempts() == 0) {
                notice.append("未执行");
            } else if (outcome.attempts() > 1) {
                notice.append("已自动重试").append(outcome.attempts() - 1).append("次仍失败");
            } else {
                notice.append("执行失败");
            }
            notice.append("，原因：").append(outcome.failureReason());
            hasDetails = true;
        }
        if (!hasDetails) {
            return reply;
        }
        if (!appendToReply) {
            // 只留痕，不给用户看
            log.warn("本轮有工具未完成（不给用户显示）{}", notice.substring(1));
            return reply;
        }
        if (reply.contains(notice.toString())) {
            return reply;
        }
        return reply.stripTrailing() + "\n\n" + notice;
    }

    static int toolFooterStart(String reply) {
        return reply == null ? -1 : reply.lastIndexOf("\n\n> _调用工具：");
    }

    /**
     * 删掉模型自己写的"我调用了某某工具"这类披露行。
     *
     * <p>只删**匹配的那一行**，不能从该行起直接截断——模型的披露行经常出现在正文中间
     * （先写一句说明再给答案），原来那样会把后面的真实答复整段丢掉。
     */
    static String stripModelToolDisclosure(String reply) {
        if (reply == null || reply.isBlank()) {
            return reply;
        }
        String normalized = reply.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        boolean stripped = false;
        // 披露标题后面通常跟一串列表项（- 调用了搜索工具 / - 已读取结果）。只删标题会留下一串
        // 没有主语的碎行，所以标题之后的连续列表项一起吃掉；遇到空行或正文就停——
        // 这是"不能从标题直接截断"那条教训的折中（2026-12-12）。
        boolean skippingList = false;
        StringBuilder kept = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (MODEL_TOOL_DISCLOSURE_LINE.matcher(trimmed).matches()) {
                stripped = true;
                skippingList = true;
                continue;
            }
            if (skippingList) {
                if (trimmed.isEmpty()) {
                    skippingList = false;
                    continue;
                }
                if (MODEL_TOOL_DISCLOSURE_ITEM.matcher(trimmed).matches()) {
                    continue;
                }
                skippingList = false;
            }
            if (kept.length() > 0) {
                kept.append('\n');
            }
            kept.append(line);
        }
        return stripped ? kept.toString().strip() : reply;
    }
}

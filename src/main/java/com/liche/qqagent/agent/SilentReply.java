package com.liche.qqagent.agent;

import java.util.regex.Pattern;

/**
 * 群聊「这轮选择不回」的约定（2026-12-16 v7：回不回由 LLM 判断，不再用代码概率拦消息）。
 *
 * <p>两姐妹都收到每条群消息；不想回/不该自己回时，只输出 {@code [不回]}（或 {@code 【不回】}/{@code [SILENT]}），
 * 代码识别后不发送、不写进对话记忆（用户消息仍保留）。
 */
public final class SilentReply {

    private SilentReply() {
    }

    /** 整条回复只有一个"不回"标记（可带全角/半角括号、句号、空白）；不匹配正常文字 */
    private static final Pattern SILENT = Pattern.compile(
            "^[\\[【(（]\\s*(不回|沉默|silent|skip|pass)\\s*[\\]】)）][。.!！~～\\s]*$",
            Pattern.CASE_INSENSITIVE);

    public static boolean isSilent(String reply) {
        return reply != null && SILENT.matcher(reply.trim()).matches();
    }

    /** 流式/提前发送的安全阀：已经出现"不回"标记时不要提前把半截发出去（等整条结束再判断） */
    public static boolean looksSilentPrefix(String partial) {
        if (partial == null || partial.isBlank()) {
            return false;
        }
        String lower = partial.toLowerCase();
        return partial.contains("[不回") || partial.contains("【不回")
                || lower.contains("[silent") || lower.contains("【silent")
                || lower.contains("[skip") || lower.contains("【skip");
    }
}

package com.liche.qqagent.channel;

import com.liche.qqagent.agent.StreamReplySink;

/** 消息通道抽象：负责「平台消息 <-> 统一 userId」转换与消息发送 */
public interface ChatChannel {

    /** 通道名（"wechat"/"qq"/"simulator"），用于回复路由 */
    default String channel() {
        return "wechat";
    }

    void sendText(String userId, String text);

    /**
     * 私聊回合结束后的钩子（2026-12-15）：实现方可以按概率去群里"冒个泡"（代码控制，不靠大模型）。
     * 默认什么都不做；只有支持群发的通道（QQ）会实现。
     *
     * @param owner           私聊对象是不是机主本人（只有机主才会触发冒泡）
     * @param privateUserText 机主刚才私聊发的内容（用于"告状"时引用一句；实现方负责截断/脱敏）
     * @param replyText       机器人私聊里的回复（可选，用于挑语气）
     */
    default void maybeGroupChimeFromPrivate(String botId, String userId, boolean owner,
                                             String privateUserText, String replyText) {
    }

    /** 多机器人场景：指定由哪个 bot(botId) 发送；默认实现退化为 sendText（单 bot 兼容） */
    default void sendTextFrom(String botId, String userId, String text) {
        sendText(userId, text);
    }

    /**
     * Sends text and reports whether the channel accepted the request.  The
     * legacy void method remains for channel implementations that cannot expose
     * transport status.
     */
    default boolean sendTextResultFrom(String botId, String userId, String text) {
        sendTextFrom(botId, userId, text);
        return true;
    }

    /** Whether the channel can distinguish transport failure from acceptance. */
    default boolean hasReliableSendStatus() {
        return false;
    }

    /**
     * 回复指定的一条入站消息。支持引用回复的通道必须使用 replyToMsgId，避免同一用户连续发消息时
     * 把较早请求的结果错误挂到最新消息上；不支持的通道可退化为普通发送。
     */
    default void sendTextReplyFrom(String botId, String userId, String replyToMsgId, String text) {
        sendTextFrom(botId, userId, text);
    }

    /** Reply variant that reports transport acceptance when the channel supports it. */
    default boolean sendTextReplyResultFrom(String botId, String userId, String replyToMsgId, String text) {
        sendTextReplyFrom(botId, userId, replyToMsgId, text);
        return true;
    }

    default boolean sendMediaReplyFrom(String botId, String userId, String replyToMsgId, OutboundMedia media) {
        return false;
    }

    /**
     * 工具进度（2026-10-22）：像 QQ 的"一条可更新的消息"那样，把「正在看视频…」这类状态
     * 追加进去，**不占被动回复额度**。不支持的通道什么都不做（进度是锦上添花）。
     */
    default void progressLine(String botId, String userId, String replyToMsgId, String line) {
    }

    /** 本轮结束：撤回那条进度消息（recall=true）或把它定格成最后状态 */
    default void closeProgress(String botId, String userId, boolean recall) {
    }

    /**
     * 发一条语音（2026-10-21）。参数是**音频的公网地址**，不是文件：QQ 的语音接口支持
     * {@code file_type=3} + {@code url}，由平台自己下载转码。不支持的通道返回 false，调用方退回文字。
     */
    /**
     * 发一道带选项按钮的选择题（2026-12-15）；不支持的通道返回 false，工具会退回文字提问。
     */
    default boolean sendChoicePrompt(String botId, String userId, String replyToMsgId, String text,
                                     java.util.List<String> options) {
        return false;
    }

    default boolean sendVoiceReplyFrom(String botId, String userId, String replyToMsgId, String audioUrl) {
        return false;
    }

    /** Best-effort removal of a bot message previously sent in this conversation. */
    default boolean deleteMessage(String botId, String userId, String messageId) {
        return false;
    }

    /** 该通道是否负责给此用户发消息（返回 botId；不属于本通道返回 null） */
    default String botIdForUser(String userId) {
        return null;
    }

    /** Whether this channel may deliver unsolicited care messages to the conversation. */
    default boolean supportsProactiveCare(String userId) {
        return true;
    }

    /**
     * 创建流式回复接收器（如 QQ stream_messages）；通道不支持流式时返回 null。
     * 返回非 null 时，AgentLoop 会把最终回复按分块推送进来（onPartial/onDone）。
     */
    default StreamReplySink createStreamSink(String userId, String msgId) {
        return null;
    }

    default void start() {
    }

    default void shutdown() {
    }
}

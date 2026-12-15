package com.liche.qqagent.channel;

/**
 * 会话 id 约定（2026-12-15 从 QQ 通道提出来公用）：
 * <ul>
 *   <li>私聊：用户 openid（撞不上任何前缀）</li>
 *   <li>QQ 群：{@code qq-group:<group_openid>}</li>
 * </ul>
 *
 * <p>群会话**既是回复目标也是会话存储键**；群聊的人设/记忆等"这是谁"的问题由
 * {@code GroupIdentityResolver} 单独解析（群里可以借用机主身份）。
 */
public final class ConversationIds {

    public static final String QQ_GROUP_PREFIX = "qq-group:";

    private ConversationIds() {
    }

    public static String qqGroup(String groupOpenid) {
        return QQ_GROUP_PREFIX + groupOpenid;
    }

    public static boolean isQqGroup(String conversationId) {
        return conversationId != null && conversationId.startsWith(QQ_GROUP_PREFIX);
    }

    /** 群消息正文里的成员前缀（{@code QqChannel#handleGroupMessage} 加上去的） */
    private static final java.util.regex.Pattern QQ_GROUP_SPEAKER_PREFIX =
            java.util.regex.Pattern.compile("^【群成员 [^】]+】");

    /** 去掉群消息的「【群成员 xxx】」前缀（斜杠指令要认出 /memory 这类命令） */
    public static String stripGroupSpeakerPrefix(String content) {
        return content == null ? null : QQ_GROUP_SPEAKER_PREFIX.matcher(content).replaceFirst("");
    }
}

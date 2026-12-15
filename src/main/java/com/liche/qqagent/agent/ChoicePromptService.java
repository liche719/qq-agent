package com.liche.qqagent.agent;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 待答的选择题（2026-12-15，配合 QQ 内联按钮）。
 *
 * <p>为什么要有这个：按钮的 {@code button_data} 只带「问题 id + 选项下标」（QQ 有长度限制，不放正文），
 * 点击回调（{@code INTERACTION_CREATE}）回来时得知道：这道题是哪个会话的、选项原文是什么、是不是过期/已答过。
 *
 * <p>同一会话再发新题会把旧题顶掉（旧卡片再点就忽略）；存在内存里、15 分钟过期——按钮是即时交互，
 * 重启后旧卡片点了就当没点（ack 失败码），不需要持久化。
 */
@org.springframework.stereotype.Component
public class ChoicePromptService {

    public record Choice(String question, String label, int index) {
    }

    private record Pending(String conversationId, String question, List<String> options, long expiresAt) {
    }

    private static final long TTL_MILLIS = 15L * 60 * 1000;
    private static final int MAX_PENDING = 200;

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, String> activeByConversation = new ConcurrentHashMap<>();

    /** 登记一道待答选择题，返回问题 id（同一会话的旧题会被顶掉） */
    public synchronized String register(String conversationId, String question, List<String> options) {
        prune();
        if (conversationId == null || conversationId.isBlank() || options == null || options.isEmpty()) {
            throw new IllegalArgumentException("选择题缺会话或选项");
        }
        String previous = activeByConversation.get(conversationId);
        if (previous != null) {
            pending.remove(previous);
        }
        String questionId = Long.toString(System.currentTimeMillis(), 36) + "-"
                + Integer.toString(ThreadLocalRandom.current().nextInt(1000, 10000));
        pending.put(questionId, new Pending(conversationId, question == null ? "" : question,
                List.copyOf(options), System.currentTimeMillis() + TTL_MILLIS));
        activeByConversation.put(conversationId, questionId);
        while (pending.size() > MAX_PENDING) {
            Iterator<String> iterator = pending.keySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            String evicted = iterator.next();
            Pending removed = pending.remove(evicted);
            if (removed != null) {
                activeByConversation.remove(removed.conversationId(), evicted);
            }
        }
        return questionId;
    }

    /**
     * 认领一次点击：会话匹配、未过期、下标合法才成功；成功后该题作废（重复点忽略）。
     * 不成功返回 null。
     */
    public synchronized Choice claim(String conversationId, String questionId, int optionIndex) {
        prune();
        if (conversationId == null || questionId == null) {
            return null;
        }
        Pending entry = pending.get(questionId);
        if (entry == null || !entry.conversationId().equals(conversationId)) {
            return null;
        }
        if (optionIndex < 0 || optionIndex >= entry.options().size()) {
            return null;
        }
        pending.remove(questionId);
        activeByConversation.remove(conversationId, questionId);
        return new Choice(entry.question(), entry.options().get(optionIndex), optionIndex);
    }

    /** 该会话又有新的人类消息进来：作废旧题（旧卡片再点忽略，避免答非所问/重复答） */
    public synchronized void cancel(String conversationId) {
        if (conversationId == null) {
            return;
        }
        String questionId = activeByConversation.remove(conversationId);
        if (questionId != null) {
            pending.remove(questionId);
        }
    }

    public synchronized void remove(String questionId) {
        if (questionId == null) {
            return;
        }
        Pending removed = pending.remove(questionId);
        if (removed != null) {
            activeByConversation.remove(removed.conversationId(), questionId);
        }
    }

    public synchronized void prune() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(entry -> {
            if (entry.getValue().expiresAt() <= now) {
                activeByConversation.remove(entry.getValue().conversationId(), entry.getKey());
                return true;
            }
            return false;
        });
    }

    public synchronized int size() {
        prune();
        return pending.size();
    }
}

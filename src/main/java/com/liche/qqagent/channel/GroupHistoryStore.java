package com.liche.qqagent.channel;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 群聊最近消息的环形缓冲（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 的 history-buffer）。
 *
 * <p>为什么需要：QQ 群里默认只有 @ 机器人的消息会推给它；就算开了全量模式，笨鱼也只在被 @ 时回复。
 * 但它回话前得知道群里刚才在聊什么（主人上一句、另一个 bot 说了什么）——所以把每条群消息都先记下来，
 * 被 @ 时取最近几条作为背景塞进这一轮输入。
 *
 * <p>内存实现，单实例够用；重启丢掉就丢掉（群聊背景不是长期记忆）。
 */
@Component
public class GroupHistoryStore {

    /** 一条群消息（只留回复要用的：谁说的、说了什么） */
    public record Line(String messageId, String speaker, String content, boolean bot, long atMillis) {
    }

    private static final int MAX_LINES_PER_GROUP = 50;
    private static final long TTL_MILLIS = 60L * 60 * 1000;

    private final ConcurrentHashMap<String, Deque<Line>> groups = new ConcurrentHashMap<>();

    /** 记一条群消息（按 msgId 去重；同群只留最近若干条） */
    public void record(String conversationId, String messageId, String speaker, String content, boolean bot) {
        if (conversationId == null || conversationId.isBlank() || content == null || content.isBlank()) {
            return;
        }
        // 机器人发来的「[不回]」是"这轮不说话"的标记，不该进群历史（也不该垫给另一边当背景）
        if (bot && com.liche.qqagent.agent.SilentReply.isSilent(content)) {
            return;
        }
        Deque<Line> deque = groups.computeIfAbsent(conversationId, key -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (deque) {
            if (messageId != null && !messageId.isBlank()) {
                for (Line line : deque) {
                    if (messageId.equals(line.messageId())) {
                        return;
                    }
                }
            }
            deque.addLast(new Line(messageId == null ? "" : messageId,
                    speaker == null || speaker.isBlank() ? "群成员" : speaker,
                    content.trim(), bot, now));
            while (deque.size() > MAX_LINES_PER_GROUP) {
                deque.removeFirst();
            }
        }
    }

    /** 最近 limit 条（旧 → 新）；过期/空的群顺手清掉 */
    public List<Line> recent(String conversationId, int limit) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        Deque<Line> deque = groups.get(conversationId);
        if (deque == null) {
            return List.of();
        }
        long cutoff = System.currentTimeMillis() - TTL_MILLIS;
        List<Line> lines = new ArrayList<>();
        synchronized (deque) {
            deque.removeIf(line -> line.atMillis() < cutoff);
            if (deque.isEmpty()) {
                groups.remove(conversationId, deque);
                return List.of();
            }
            int max = Math.max(1, limit);
            int skip = Math.max(0, deque.size() - max);
            int index = 0;
            for (Line line : deque) {
                if (index++ >= skip) {
                    lines.add(line);
                }
            }
        }
        return lines;
    }

    public void clear(String conversationId) {
        if (conversationId != null) {
            groups.remove(conversationId);
        }
    }

    /** 清掉超过 TTL 的群（QqChannel 的定时清理顺手调用，避免群记录只增不减） */
    public void prune() {
        long cutoff = System.currentTimeMillis() - TTL_MILLIS;
        groups.entrySet().removeIf(entry -> {
            Deque<Line> deque = entry.getValue();
            synchronized (deque) {
                deque.removeIf(line -> line.atMillis() < cutoff);
                return deque.isEmpty();
            }
        });
    }
}

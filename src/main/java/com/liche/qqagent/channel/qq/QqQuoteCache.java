package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.liche.qqagent.channel.InboundAttachment;
import org.springframework.web.client.RestClient;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 引用消息缓存 + 回查（2026-12-15 从 {@code QqChannel} 拆出）。
 *
 * <p>QQ 的引用事件有时只带 messageId、不带原文，只能回查。这里负责三件事：
 * 记住最近收到的消息（短期、按 userId 隔离）、引用事件没带正文时先查本地缓存、
 * 查不到再向平台回查（查到写回缓存）。<b>计数与错误上报仍由 channel 通过
 * {@link Gateway} 回调完成</b>——这个类只管缓存与查询本身，
 * 拆出来之后可以直接写单测，不用起 WebSocket / Spring 上下文。
 */
final class QqQuoteCache {

    /** channel 提供的能力：token、HTTP 客户端、以及查询结果的回调 */
    interface Gateway {
        String accessToken();

        RestClient restClient();

        ObjectMapper objectMapper();

        void onLookupSuccess();

        /** 回查能连上、但平台返回的内容是空的（原实现里只加失败计数，不算 API 错误） */
        void onLookupEmpty();

        void onLookupFailure(Exception error, String userId, String messageId);
    }

    private record Entry(QqQuoteMessage message, long expiresAt) {
    }

    private final Gateway gateway;
    private final long ttlMillis;
    private final int maxEntries;
    private final ConcurrentMap<String, Entry> messages = new ConcurrentHashMap<>();

    QqQuoteCache(Gateway gateway, long ttlMillis, int maxEntries) {
        this.gateway = gateway;
        this.ttlMillis = ttlMillis;
        this.maxEntries = maxEntries;
    }

    /** 当前缓存条数（诊断 / 单测用） */
    int size() {
        return messages.size();
    }

    static boolean isEmpty(QqQuoteMessage quote) {
        return quote == null
                || (quote.content().isBlank() && quote.imageUrls().isEmpty() && quote.attachments().isEmpty());
    }

    /** 记下收到的一条消息（messageId 为空直接忽略），顺带清理过期项 */
    void remember(String userId, String messageId, String content, List<String> images,
                  List<InboundAttachment> attachments) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        messages.put(key(userId, messageId), new Entry(new QqQuoteMessage(messageId,
                content == null ? "" : content, images == null ? List.of() : List.copyOf(images),
                attachments == null ? List.of() : List.copyOf(attachments)), now + ttlMillis));
        prune(now);
    }

    /** 解析引用：事件自带正文优先；没有就查本地缓存；再没有就向平台回查 */
    QqQuoteMessage resolve(String userId, JsonNode event) {
        QqQuoteMessage embedded = QqQuoteMessage.fromEvent(event);
        if (!embedded.content().isBlank() || !embedded.imageUrls().isEmpty()
                || !embedded.attachments().isEmpty()) {
            return embedded;
        }
        if (embedded.messageId().isBlank()) {
            return embedded;
        }
        String cacheKey = key(userId, embedded.messageId());
        Entry cached = messages.get(cacheKey);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
            return cached.message();
        }
        if (cached != null) {
            messages.remove(cacheKey, cached);
        }
        try {
            RestClient client = gateway.restClient();
            // 2026-12-15 群聊补齐：引用回查按会话类型走群/私聊路径（userId 可能是 qq-group:xxx）
            String template = QqMessages.isGroup(userId)
                    ? "/v2/groups/{openid}/messages/{messageId}"
                    : "/v2/users/{openid}/messages/{messageId}";
            String response = client.get()
                    .uri(template, QqMessages.targetOpenid(userId), embedded.messageId())
                    .header("Authorization", "QQBot " + gateway.accessToken())
                    .retrieve().body(String.class);
            QqQuoteMessage fetched = QqQuoteMessage.fromLookup(
                    gateway.objectMapper().readTree(response), embedded.messageId());
            if (!fetched.content().isBlank() || !fetched.imageUrls().isEmpty()
                    || !fetched.attachments().isEmpty()) {
                gateway.onLookupSuccess();
                remember(userId, fetched.messageId(), fetched.content(), fetched.imageUrls(),
                        fetched.attachments());
                return fetched;
            }
            gateway.onLookupEmpty();
        } catch (Exception exception) {
            gateway.onLookupFailure(exception, userId, embedded.messageId());
        }
        return embedded;
    }

    /** 清理过期项 */
    void prune(long now) {
        messages.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
    }

    /** 超过上限时按过期时间从近到远裁掉（和原来的 trimQuoteCache 一致） */
    void trim() {
        int overflow = messages.size() - maxEntries;
        if (overflow <= 0) {
            return;
        }
        messages.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> entry.getValue().expiresAt()))
                .limit(overflow)
                .forEach(entry -> messages.remove(entry.getKey(), entry.getValue()));
    }

    void clear() {
        messages.clear();
    }

    private static String key(String userId, String messageId) {
        return userId + '\u0000' + messageId;
    }
}

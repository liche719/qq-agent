package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 引用消息缓存（2026-12-15 从 QqChannel 拆出后的单测）。
 *
 * <p>原来这段只能在 1800 行的 QqChannel 里靠读代码确认；拆出来之后可以像这样逐条钉住行为：
 * 事件自带正文优先、没带正文查缓存、缓存按用户隔离、回查失败走回调、裁剪按过期时间。
 */
class QqQuoteCacheTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode referenceOnly(String messageId) throws Exception {
        return JSON.readTree("{\"message_reference\":{\"message_id\":\"" + messageId + "\"}}");
    }

    private static QqQuoteCache.Gateway gateway() {
        QqQuoteCache.Gateway gateway = mock(QqQuoteCache.Gateway.class);
        when(gateway.accessToken()).thenReturn("token");
        when(gateway.objectMapper()).thenReturn(JSON);
        return gateway;
    }

    @Test
    void embeddedContentWinsWithoutTouchingCacheOrNetwork() throws Exception {
        QqQuoteCache.Gateway gateway = gateway();
        QqQuoteCache cache = new QqQuoteCache(gateway, 60_000, 16);
        JsonNode event = JSON.readTree("{\"message_reference\":{\"message_id\":\"m1\","
                + "\"message\":{\"id\":\"m1\",\"content\":\"原文在这里\"}}}");
        QqQuoteMessage resolved = cache.resolve("u1", event);
        assertEquals("原文在这里", resolved.content());
        verify(gateway, never()).restClient();
        verify(gateway, never()).onLookupSuccess();
    }

    @Test
    void referenceWithoutBodyIsServedFromLocalCache() throws Exception {
        QqQuoteCache.Gateway gateway = gateway();
        QqQuoteCache cache = new QqQuoteCache(gateway, 60_000, 16);
        cache.remember("u1", "m1", "刚才说的话", List.of(), List.of());
        QqQuoteMessage resolved = cache.resolve("u1", referenceOnly("m1"));
        assertEquals("刚才说的话", resolved.content());
        verify(gateway, never()).restClient();
    }

    @Test
    void cacheIsPerUser() throws Exception {
        QqQuoteCache.Gateway gateway = gateway();
        when(gateway.restClient()).thenThrow(new IllegalStateException("offline"));
        QqQuoteCache cache = new QqQuoteCache(gateway, 60_000, 16);
        cache.remember("u1", "m1", "u1 的话", List.of(), List.of());
        // 另一个用户拿同一个 messageId 引用，不能拿到 u1 的缓存
        QqQuoteMessage resolved = cache.resolve("u2", referenceOnly("m1"));
        assertEquals("", resolved.content());
        verify(gateway).onLookupFailure(any(), anyString(), anyString());
    }

    @Test
    void blankMessageIdOrMissingReferenceStaysEmpty() throws Exception {
        QqQuoteCache.Gateway gateway = gateway();
        QqQuoteCache cache = new QqQuoteCache(gateway, 60_000, 16);
        assertEquals("", cache.resolve("u1", JSON.readTree("{\"content\":\"hi\"}")).content());
        verify(gateway, never()).restClient();
    }

    @Test
    void lookupFailureIsReportedThroughGateway() throws Exception {
        QqQuoteCache.Gateway gateway = gateway();
        when(gateway.restClient()).thenThrow(new IllegalStateException("offline"));
        QqQuoteCache cache = new QqQuoteCache(gateway, 60_000, 16);
        QqQuoteMessage resolved = cache.resolve("u1", referenceOnly("missing"));
        assertEquals("", resolved.content());
        verify(gateway).onLookupFailure(any(IllegalStateException.class), anyString(), anyString());
        verify(gateway, never()).onLookupSuccess();
    }

    @Test
    void trimKeepsNewestEntriesWhenOverCapacity() {
        QqQuoteCache cache = new QqQuoteCache(mock(QqQuoteCache.Gateway.class), 600_000, 2);
        cache.remember("u1", "m1", "一", List.of(), List.of());
        cache.remember("u1", "m2", "二", List.of(), List.of());
        cache.remember("u1", "m3", "三", List.of(), List.of());
        assertEquals(3, cache.size());
        cache.trim();
        assertEquals(2, cache.size());
    }

    @Test
    void isEmptyFollowsContentImagesAndAttachments() {
        assertTrue(QqQuoteCache.isEmpty(null));
        assertTrue(QqQuoteCache.isEmpty(new QqQuoteMessage("m1", "", List.of(), List.of())));
        assertFalse(QqQuoteCache.isEmpty(new QqQuoteMessage("m1", "有字", List.of(), List.of())));
        assertFalse(QqQuoteCache.isEmpty(new QqQuoteMessage("m1", "", List.of("http://x"), List.of())));
    }

    @Test
    void clearDropsEverything() {
        QqQuoteCache cache = new QqQuoteCache(mock(QqQuoteCache.Gateway.class), 600_000, 16);
        cache.remember("u1", "m1", "一", List.of(), List.of());
        cache.clear();
        assertEquals(0, cache.size());
    }
}

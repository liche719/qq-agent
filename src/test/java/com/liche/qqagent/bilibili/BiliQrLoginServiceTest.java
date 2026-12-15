package com.liche.qqagent.bilibili;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 扫码登录里的纯逻辑：Set-Cookie 合并、状态码映射、轮询 URL 拼接。
 */
class BiliQrLoginServiceTest {

    @Test
    void mergesSetCookieHeadersTakingLastValueAndDroppingAttributes() {
        String merged = BiliQrLoginService.mergeSetCookies(List.of(
                "SESSDATA=old; Path=/; HttpOnly; Secure",
                "bili_jct=csrf123; Path=/",
                "SESSDATA=new%2Cvalue; Path=/; Domain=.bilibili.com",
                "DedeUserID=42; Path=/",
                "buvid3=b3; Path=/"));
        assertTrue(merged.contains("SESSDATA=new%2Cvalue"), merged);
        assertFalse(merged.contains("SESSDATA=old"), merged);
        assertTrue(merged.contains("bili_jct=csrf123"), merged);
        assertTrue(merged.contains("DedeUserID=42"), merged);
        assertFalse(merged.contains("Path="), merged);
        assertFalse(merged.contains("HttpOnly"), merged);
    }

    @Test
    void mergeSkipsEmptyValuesAndKeepsEqualsInsideValue() {
        assertEquals("bili_jct=a=b", BiliQrLoginService.mergeSetCookies(List.of(
                "SESSDATA=; Max-Age=0", "bili_jct=a=b; Path=/", "garbage", "=nokey")));
        assertEquals("", BiliQrLoginService.mergeSetCookies(List.of()));
        assertEquals("", BiliQrLoginService.mergeSetCookies(null));
    }

    @Test
    void stateMappingTreatsZeroAsConfirmedJustLike86100() {
        // 实测登录成功时 data.code 是 0 而不是 86100；只认 86100 会把成功帧当 unknown。
        assertEquals("confirmed", BiliQrLoginService.stateOf(0));
        assertEquals("confirmed", BiliQrLoginService.stateOf(86100));
        assertEquals("pending", BiliQrLoginService.stateOf(86101));
        assertEquals("scanned", BiliQrLoginService.stateOf(86090));
        assertEquals("expired", BiliQrLoginService.stateOf(86038));
        assertEquals("unknown", BiliQrLoginService.stateOf(12345));
    }

    @Test
    void stateTextIsConsistentWithState() {
        assertTrue(BiliQrLoginService.textOf(0).contains("登录成功"));
        assertTrue(BiliQrLoginService.textOf(86100).contains("登录成功"));
        assertTrue(BiliQrLoginService.textOf(86101).contains("等待扫码"));
        assertTrue(BiliQrLoginService.textOf(86090).contains("确认"));
        assertTrue(BiliQrLoginService.textOf(86038).contains("过期"));
        assertTrue(BiliQrLoginService.textOf(999).contains("999"));
    }

    @Test
    void pollUrlEncodesKeySoItCannotInjectExtraQueryParams() {
        String url = BiliQrLoginService.pollUrl("a&source=evil");
        assertTrue(url.startsWith("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?"), url);
        assertTrue(url.contains("qrcode_key=a%26source%3Devil"), url);
        assertEquals(1, occurrences(url, "source="), url);
        assertTrue(url.endsWith("&source=main-fe-header"), url);
        assertTrue(BiliQrLoginService.pollUrl(null).contains("qrcode_key=&source=main-fe-header"));
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }
}

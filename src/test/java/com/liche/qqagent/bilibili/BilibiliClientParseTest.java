package com.liche.qqagent.bilibili;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 视频号/链接解析与短链跳转校验。
 *
 * <p>短链用本机 loopback 的一次性假服务器模拟 302，不碰外网。
 */
class BilibiliClientParseTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static BilibiliClient client() {
        return new BilibiliClient(MAPPER, "", 5);
    }

    @Test
    void parsesBvFromUrlAndKeepsPage() throws Exception {
        BilibiliClient.VideoRef ref = client().parse(
                "https://www.bilibili.com/video/BV1xx411c7mD?p=3&vd_source=abc");
        assertEquals("BV1xx411c7mD", ref.bvid());
        assertNull(ref.aid());
        assertEquals(3, ref.page());
    }

    @Test
    void parsesBvFromFreeText() throws Exception {
        BilibiliClient.VideoRef ref = client().parse("看看这个 BV1xx411c7mD 挺有意思");
        assertEquals("BV1xx411c7mD", ref.bvid());
        assertNull(ref.page());
    }

    @Test
    void parsesAvAndPageCaseInsensitively() throws Exception {
        BilibiliClient.VideoRef fromUrl = client().parse("https://www.bilibili.com/video/av170001?p=2");
        assertNull(fromUrl.bvid());
        assertEquals(170001L, fromUrl.aid());
        assertEquals(2, fromUrl.page());

        BilibiliClient.VideoRef upper = client().parse("AV170001");
        assertEquals(170001L, upper.aid());
    }

    @Test
    void invalidPageIsIgnored() throws Exception {
        assertNull(client().parse("BV1xx411c7mD?p=0").page());
        assertNull(client().parse("BV1xx411c7mD?p=abc").page());
    }

    @Test
    void blankOrUnrecognizedInputIsDeterministicFailure() {
        for (String input : new String[]{null, "", "   ", "随便一句话", "www.example.com/hello"}) {
            BilibiliClient.BilibiliException error = assertThrows(
                    BilibiliClient.BilibiliException.class, () -> client().parse(input));
            assertFalse(error.getMessage().isBlank());
        }
    }

    @Test
    void malformedHttpUrlIsDeterministicFailureNotIllegalArgument() {
        BilibiliClient.BilibiliException error = assertThrows(
                BilibiliClient.BilibiliException.class, () -> client().parse("https//b23.tv/abc"));
        assertTrue(error.getMessage().contains("链接格式不对"), error.getMessage());
        assertThrows(BilibiliClient.BilibiliException.class, () -> client().parse("http://"));
    }

    @Test
    void shortLinkRedirectToBilibiliResolvesVideoAndPage() throws Exception {
        BilibiliClient.VideoRef ref = parseViaRedirect("https://www.bilibili.com/video/BV1xx411c7mD?p=3");
        assertEquals("BV1xx411c7mD", ref.bvid());
        assertEquals(3, ref.page());
    }

    @Test
    void shortLinkRedirectToBilibiliShortDomainIsAccepted() throws Exception {
        // 跳到 b23.tv 本身也不算"非 B 站"；这里没有 BV，应落到"没找到视频号"而不是"不是 B 站"
        BilibiliClient.BilibiliException error = assertThrows(
                BilibiliClient.BilibiliException.class, () -> parseViaRedirect("https://b23.tv/next"));
        assertTrue(error.getMessage().contains("没找到视频号"), error.getMessage());
    }

    @Test
    void redirectToEvilHostWithBilibiliInQueryIsRejected() {
        BilibiliClient.BilibiliException error = assertThrows(BilibiliClient.BilibiliException.class,
                () -> parseViaRedirect("https://evil.com/?next=bilibili.com/video/BV1xx411c7mD"));
        assertTrue(error.getMessage().contains("不是 B 站"), error.getMessage());
    }

    @Test
    void redirectToBilibiliSuffixLookalikeHostIsRejected() {
        BilibiliClient.BilibiliException error = assertThrows(BilibiliClient.BilibiliException.class,
                () -> parseViaRedirect("https://www.bilibili.com.evil.com/video/BV1xx411c7mD"));
        assertTrue(error.getMessage().contains("不是 B 站"), error.getMessage());
    }

    @Test
    void isBilibiliUrlMatchesRealHostsOnly() {
        assertTrue(BilibiliClient.isBilibiliUrl("https://www.bilibili.com/video/BV1xx411c7mD"));
        assertTrue(BilibiliClient.isBilibiliUrl("https://bilibili.com/"));
        assertTrue(BilibiliClient.isBilibiliUrl("https://m.bilibili.com/video/av170001"));
        assertTrue(BilibiliClient.isBilibiliUrl("http://b23.tv/abc"));
        assertTrue(BilibiliClient.isBilibiliUrl("https://WWW.BILIBILI.COM/x"));

        assertFalse(BilibiliClient.isBilibiliUrl("https://evil.com/?u=bilibili.com"));
        assertFalse(BilibiliClient.isBilibiliUrl("https://evil.com/b23.tv"));
        assertFalse(BilibiliClient.isBilibiliUrl("https://bilibili.com.evil.com/video/BV1xx411c7mD"));
        assertFalse(BilibiliClient.isBilibiliUrl("https://evilbilibili.com/"));
        assertFalse(BilibiliClient.isBilibiliUrl("https://b23.tv.evil.com/abc"));
        assertFalse(BilibiliClient.isBilibiliUrl("ftp://www.bilibili.com/video/BV1xx411c7mD"));
        assertFalse(BilibiliClient.isBilibiliUrl("not a url"));
        assertFalse(BilibiliClient.isBilibiliUrl(null));
    }

    /** 起一个本机一次性 HTTP 服务，对任意请求回 302 + 指定 Location，然后 parse 这个 http 地址。 */
    private static BilibiliClient.VideoRef parseViaRedirect(String location) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            Thread responder = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader in = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = in.readLine()) != null && !line.isEmpty()) {
                        // 读完请求头再回，避免客户端还在写就被关连接
                    }
                    String response = "HTTP/1.1 302 Found\r\n"
                            + "Location: " + location + "\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n";
                    socket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (IOException ignored) {
                    // 测试里只关心客户端行为
                }
            });
            responder.setDaemon(true);
            responder.start();
            try {
                return client().parse("http://127.0.0.1:" + port + "/short");
            } finally {
                responder.join(2000);
            }
        }
    }
}

package com.liche.qqagent.bilibili;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cookie 串的拼/拆（正常化、取字段、只列字段名）；都是无网络纯逻辑。
 */
class BiliClientCookieSupportTest {

    @Test
    void normalizesRawSessdataValueIntoFullCookieHeader() {
        String header = BiliClientCookieSupport.normalize("abc%2Cdef");
        assertTrue(header.startsWith("SESSDATA=abc%2Cdef"), header);
        assertTrue(header.contains("buvid3="), header);
    }

    @Test
    void normalizesWholeCookieStringAndAddsBuvid3OnlyOnce() {
        String header = BiliClientCookieSupport.normalize("SESSDATA=a; bili_jct=b; DedeUserID=42");
        assertTrue(header.contains("SESSDATA=a"), header);
        assertTrue(header.contains("bili_jct=b"), header);
        assertTrue(header.contains("DedeUserID=42"), header);
        assertEquals(1, occurrences(header, "buvid3="), header);

        String existing = BiliClientCookieSupport.normalize("SESSDATA=a; buvid3=keepme");
        assertTrue(existing.contains("buvid3=keepme"), existing);
        assertEquals(1, occurrences(existing, "buvid3="), existing);
    }

    @Test
    void normalizeHandlesNullBlankAndStripsLineBreaks() {
        assertEquals("", BiliClientCookieSupport.normalize(null));
        assertEquals("", BiliClientCookieSupport.normalize("   "));

        String header = BiliClientCookieSupport.normalize("SESSDATA=a\r\nX-Injected: 1");
        assertFalse(header.contains("\r"), header);
        assertFalse(header.contains("\n"), header);
    }

    @Test
    void fieldExtractsByNameCaseInsensitivelyAndKeepsEqualsInValue() {
        String cookie = "SESSDATA=abc; bili_jct=csrf; DedeUserID=42; weird=a=b=c";
        assertEquals("abc", BiliClientCookieSupport.field(cookie, "SESSDATA"));
        assertEquals("abc", BiliClientCookieSupport.field(cookie, "sessdata"));
        assertEquals("csrf", BiliClientCookieSupport.field(cookie, "bili_jct"));
        assertEquals("42", BiliClientCookieSupport.field(cookie, "DedeUserID"));
        assertEquals("a=b=c", BiliClientCookieSupport.field(cookie, "weird"));
        assertEquals("", BiliClientCookieSupport.field(cookie, "missing"));
        assertEquals("", BiliClientCookieSupport.field(null, "SESSDATA"));
    }

    @Test
    void namesListsOnlyFieldNamesNeverValues() {
        String names = BiliClientCookieSupport.names("SESSDATA=supersecret; bili_jct=csrf-token; DedeUserID=42");
        assertEquals("SESSDATA,bili_jct,DedeUserID", names);
        assertFalse(names.contains("supersecret"), names);
        assertFalse(names.contains("csrf-token"), names);
        assertEquals("(空)", BiliClientCookieSupport.names(null));
        assertEquals("(空)", BiliClientCookieSupport.names("no-equals"));
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }
}

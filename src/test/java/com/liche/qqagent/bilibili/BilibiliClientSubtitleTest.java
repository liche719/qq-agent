package com.liche.qqagent.bilibili;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 字幕轨位置、字幕选择优先级、时间/时长解析、按标题搜索匹配的纯逻辑。
 */
class BilibiliClientSubtitleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void humanChineseBeatsAiChineseEvenWhenAiComesFirst() throws Exception {
        // 真实场景：B 站同时给 ai-zh 与人工 zh-CN，AI 轨排在数组前面。
        // 旧实现把 ai-zh 和 zh-CN 放同一档取第一条，结果优先拿了 AI 字幕。
        List<JsonNode> tracks = tracks(track("ai-zh", 1), track("zh-CN", 0));
        assertEquals("zh-CN", BilibiliClient.pick(tracks).path("lan").asText());
    }

    @Test
    void aiChineseIsUsedWhenNoHumanChineseExists() throws Exception {
        List<JsonNode> tracks = tracks(track("zh-TW", 0), track("ai-zh", 1));
        assertEquals("zh-TW", BilibiliClient.pick(tracks).path("lan").asText());

        List<JsonNode> onlyAi = tracks(track("en-US", 0), track("ai-zh", 1));
        assertEquals("ai-zh", BilibiliClient.pick(onlyAi).path("lan").asText());
    }

    @Test
    void humanNonChineseBeatsAiNonChinese() throws Exception {
        List<JsonNode> tracks = tracks(track("ai-en", 1), track("en-US", 0));
        assertEquals("en-US", BilibiliClient.pick(tracks).path("lan").asText());
    }

    @Test
    void fallsBackToFirstTrackWhenAllAreAiNonChinese() throws Exception {
        List<JsonNode> tracks = tracks(track("ai-ja", 1), track("ai-en", 1));
        assertEquals("ai-ja", BilibiliClient.pick(tracks).path("lan").asText());
    }

    @Test
    void anyChineseVariantIsPreferredOverOtherLanguages() throws Exception {
        List<JsonNode> tracks = tracks(track("en-US", 0), track("zh-HK", 0));
        assertEquals("zh-HK", BilibiliClient.pick(tracks).path("lan").asText());
    }

    @Test
    void findsSubtitlesInAllKnownShapes() throws Exception {
        JsonNode nested = MAPPER.readTree(
                "{\"data\":{\"subtitle\":{\"subtitles\":[{\"lan\":\"zh-CN\"}]}}}");
        assertEquals(1, BilibiliClient.findSubtitles(nested.path("data")).size());

        JsonNode listShape = MAPPER.readTree(
                "{\"data\":{\"subtitle\":{\"list\":[{\"lan\":\"zh-CN\"}]}}}");
        assertEquals(1, BilibiliClient.findSubtitles(listShape.path("data")).size());

        JsonNode flat = MAPPER.readTree(
                "{\"data\":{\"subtitles\":[{\"lan\":\"zh-CN\"}]}}");
        assertEquals(1, BilibiliClient.findSubtitles(flat.path("data")).size());

        JsonNode emptyArray = MAPPER.readTree("{\"data\":{\"subtitle\":{\"subtitles\":[]}}}");
        JsonNode found = BilibiliClient.findSubtitles(emptyArray.path("data"));
        assertNotNull(found);
        assertEquals(0, found.size());

        // 旧写法里 subtitle 是对象不是数组，不能误当轨道数组
        assertNull(BilibiliClient.findSubtitles(MAPPER.readTree("{\"data\":{\"subtitle\":{}}}").path("data")));
        assertNull(BilibiliClient.findSubtitles(MAPPER.readTree("{}").path("data")));
        assertNull(BilibiliClient.findSubtitles(null));
    }

    @Test
    void formatsSubtitleTimestamp() {
        assertEquals("00:00", BilibiliClient.timestamp(0));
        assertEquals("00:59", BilibiliClient.timestamp(59.9));
        assertEquals("01:00", BilibiliClient.timestamp(60));
        assertEquals("1:02:03", BilibiliClient.timestamp(3723.4));
        assertEquals("00:00", BilibiliClient.timestamp(-5));
    }

    @Test
    void parsesDurationText() {
        assertEquals(754, BilibiliClient.seconds("12:34"));
        assertEquals(3723, BilibiliClient.seconds("1:02:03"));
        assertEquals(5, BilibiliClient.seconds("00:05"));
        assertEquals(0, BilibiliClient.seconds(""));
        assertEquals(0, BilibiliClient.seconds(null));
        assertEquals(0, BilibiliClient.seconds("abc"));
        assertEquals(0, BilibiliClient.seconds("12:xx"));
    }

    @Test
    void searchMatchesTitleVerbatimAfterDetagAndWhitespaceNormalization() throws Exception {
        JsonNode root = MAPPER.readTree("""
                {"code":0,"data":{"result":[
                  {"bvid":"BV1other0001","title":"<em class=\\"keyword\\">AI</em> 记忆 入门"},
                  {"bvid":"BV1xx411c7mD","title":"<em class=\\"keyword\\">AI</em> &amp; 记忆 视频"}
                ]}}
                """);
        assertEquals("BV1xx411c7mD", BilibiliClient.matchSearchTitle(root, "AI & 记忆视频"));
        assertNull(BilibiliClient.matchSearchTitle(root, "AI 记忆"));
    }

    @Test
    void searchNoMatchOrMissingBvidReturnsNull() throws Exception {
        JsonNode noBvid = MAPPER.readTree("""
                {"code":0,"data":{"result":[{"bvid":"","title":"完全一致的标题"}]}}
                """);
        assertNull(BilibiliClient.matchSearchTitle(noBvid, "完全一致的标题"));

        JsonNode emptyResult = MAPPER.readTree("{\"code\":0,\"data\":{}}");
        assertNull(BilibiliClient.matchSearchTitle(emptyResult, "任何标题"));
    }

    @Test
    void searchApiFailureIsNotReportedAsNoMatch() throws Exception {
        // 旧实现 code != 0 直接返回 null，上层会说"搜过了，没有标题一致的视频"——实际是搜索失败。
        JsonNode riskControl = MAPPER.readTree("""
                {"code":-412,"message":"请求过于频繁"}
                """);
        BilibiliClient.BilibiliException error = assertThrows(BilibiliClient.BilibiliException.class,
                () -> BilibiliClient.matchSearchTitle(riskControl, "某个标题"));
        assertTrue(error.getMessage().contains("失败"), error.getMessage());
        assertTrue(error.getMessage().contains("-412"), error.getMessage());
        assertTrue(error.getMessage().contains("请求过于频繁"), error.getMessage());
    }

    private static JsonNode track(String lan, int aiType) throws Exception {
        return MAPPER.readTree("{\"lan\":\"" + lan + "\",\"ai_type\":" + aiType
                + ",\"subtitle_url\":\"//aisubtitle.hdslb.com/x.json\"}");
    }

    private static List<JsonNode> tracks(JsonNode... items) {
        List<JsonNode> list = new ArrayList<>(List.of(items));
        return list;
    }
}

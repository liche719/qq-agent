package com.liche.qqagent.channel.qq;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * QQ 内联表情标签清洗（2026-12-15 增强为「表情语义」）。
 *
 * <p>背景：入站文本里表情是 `<faceType=1,faceId="5",ext="...">`（ext 是 base64 JSON，
 * text 字段是表情名）。原来一律压成 [表情]，模型读不到情绪；现在能解出名字/emoji。
 */
class QqInlineTagsTest {

    @Test
    void decodesFaceNameFromExtBase64() {
        assertEquals("【表情: 流泪】",
                QqChannel.cleanInlineTags("<faceType=1,faceId=\"5\",ext=\"eyJ0ZXh0Ijoi5rWB5rOqIn0=\">"));
    }

    @Test
    void fallsBackToGenericMarkerWhenExtIsBroken() {
        assertEquals("好啊 [表情] 走起",
                QqChannel.cleanInlineTags("好啊 <faceType=1,faceId=\"5\",ext=\"not-base64\"> 走起"));
    }

    @Test
    void collapsesRepeatedGenericMarkers() {
        assertEquals("[表情]", QqChannel.cleanInlineTags(
                "<faceType=1,faceId=\"5\"><faceType=1,faceId=\"5\"><faceType=1,faceId=\"5\">"));
    }

    @Test
    void mapsLegacyFaceIdsToEmoji() {
        assertEquals("😭", QqChannel.cleanInlineTags("[<face,id=5/>]"));
        assertEquals("😊", QqChannel.cleanInlineTags("[<face,id=0/>]"));
        assertEquals("[表情]", QqChannel.cleanInlineTags("[<face,id=9999/>]"));
    }

    @Test
    void keepsSurroundingText() {
        assertEquals("好啊 [表情] 走起",
                QqChannel.cleanInlineTags("好啊 <faceType=1,faceId=\"5\"> 走起"));
    }

    @Test
    void collapsesRepeatedNamedMarkers() {
        assertEquals("【表情: 流泪】",
                QqChannel.cleanInlineTags(
                        "<faceType=1,faceId=\"5\",ext=\"eyJ0ZXh0Ijoi5rWB5rOqIn0=\">"
                                + "<faceType=1,faceId=\"5\",ext=\"eyJ0ZXh0Ijoi5rWB5rOqIn0=\">"));
    }

    @Test
    void leavesOrdinaryTextAlone() {
        assertEquals("今天下午三点上课", QqChannel.cleanInlineTags("今天下午三点上课"));
    }

    @Test
    void handlesNullAndBlank() {
        assertEquals("", QqChannel.cleanInlineTags(null));
        assertEquals("", QqChannel.cleanInlineTags("   "));
    }
}

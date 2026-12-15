package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QqAttachmentParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void preservesNonImageMediaTypesAsAttachments() throws Exception {
        var data = objectMapper.readTree("""
                {"attachments":[
                  {"url":"https://example/video.mp4","content_type":"video/mp4","filename":"video.mp4"},
                  {"url":"https://example/audio.silk","content_type":"audio/silk","filename":"voice.silk"},
                  {"url":"https://example/photo.jpg","content_type":"image/jpeg","filename":"photo.jpg"}
                ]}
                """);

        QqAttachmentParser.Payload payload = QqAttachmentParser.parse(data);

        assertEquals(1, payload.images().size());
        assertEquals(1, payload.attachments().size(), "音频不再当文档附件，转成语音处理");
        assertTrue(payload.attachments().stream().anyMatch(item -> "video/mp4".equals(item.contentType())));
        assertTrue(payload.untranscribedVoice(), "没转写的语音要标出来（让模型如实说听不到）");
        assertEquals(1, payload.voiceCount());
    }

    @Test
    void voiceAsrTranscriptBecomesText() throws Exception {
        var data = objectMapper.readTree("""
                {"attachments":[
                  {"url":"https://example/voice.amr","content_type":"voice",
                   "asr_refer_text":"明天早上八点叫我起床"}
                ]}
                """);

        QqAttachmentParser.Payload payload = QqAttachmentParser.parse(data);

        assertTrue(payload.attachments().isEmpty());
        assertEquals(List.of("明天早上八点叫我起床"), payload.voiceTexts());
        assertTrue(!payload.untranscribedVoice());
        assertTrue(payload.voiceSection().contains("【他发来的语音转写】明天早上八点叫我起床"));
    }

    @Test
    void parsesNestedElementsButDoesNotLeakQuotedMedia() throws Exception {
        var data = objectMapper.readTree("""
                {"msg_elements":[
                  {"element_type":1,"attachments":[{"url":"https://example.test/a.pdf","content_type":"application/pdf","filename":"a.pdf"}]},
                  {"message_type":103,"attachments":[{"url":"https://example.test/old.png","content_type":"image/png"}]}
                ]}
                """);

        QqAttachmentParser.Payload payload = QqAttachmentParser.parse(data);

        assertEquals(1, payload.attachments().size());
        assertEquals("a.pdf", payload.attachments().getFirst().name());
        assertTrue(payload.images().isEmpty());
    }
}

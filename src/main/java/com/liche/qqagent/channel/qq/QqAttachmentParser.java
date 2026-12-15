package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.liche.qqagent.channel.InboundAttachment;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Converts QQ attachment JSON into channel-neutral image/file/voice collections.
 *
 * <p>2026-12-15 加语音：QQ 语音附件带平台转写 {@code asr_refer_text}（也有不带的时候）。
 * 原来音频一律当文件塞进文档提取，必然读失败；现在把转写拿进消息文本，
 * 没转写的明确标成"听不到"（不编内容），并且不再把它当文档附件。
 */
final class QqAttachmentParser {

    private QqAttachmentParser() {
    }

    static Payload parse(JsonNode data) {
        Collector collector = new Collector();
        collector.collect(data.path("attachments"), false, 0);
        collector.collect(data.path("msg_elements"), false, 0);
        return new Payload(List.copyOf(collector.images), List.copyOf(collector.attachments),
                List.copyOf(collector.voiceTexts), collector.untranscribedVoice);
    }

    private static final class Collector {
        final Set<String> images = new LinkedHashSet<>();
        final Set<InboundAttachment> attachments = new LinkedHashSet<>();
        final List<String> voiceTexts = new ArrayList<>();
        boolean untranscribedVoice;

        void collect(JsonNode node, boolean quoted, int depth) {
            if (node == null || node.isMissingNode() || node.isNull() || depth > 8 || quoted) {
                return;
            }
            if (node.isArray()) {
                for (JsonNode child : node) {
                    collect(child, quoted, depth + 1);
                }
                return;
            }
            if (!node.isObject()) {
                return;
            }
            if ("103".equals(first(node, "message_type", "messageType", "msg_type", "msgType"))) {
                return;
            }
            String url = first(node, "url", "resource_url", "resourceUrl", "file_url", "fileUrl");
            String contentType = first(node, "content_type", "contentType", "mime_type", "mimeType")
                    .toLowerCase(java.util.Locale.ROOT);
            String asr = first(node, "asr_refer_text", "asrReferText", "voice_text", "voiceText");
            boolean voice = !asr.isBlank()
                    || contentType.startsWith("audio/")
                    || "voice".equals(contentType)
                    || "audio".equals(contentType);
            if (voice) {
                if (!asr.isBlank()) {
                    voiceTexts.add(asr.trim());
                } else {
                    untranscribedVoice = true;
                }
            } else if (!url.isBlank()) {
                if (contentType.startsWith("image/")) {
                    images.add(url);
                } else {
                    attachments.add(new InboundAttachment(
                            first(node, "filename", "file_name", "fileName", "name"), contentType, url));
                }
            }
            collect(node.path("attachments"), false, depth + 1);
            collect(node.path("msg_elements"), false, depth + 1);
        }
    }

    private static String first(JsonNode node, String... names) {
        for (String name : names) {
            String value = node.path(name).asText("");
            if (!value.isBlank()) return value;
        }
        return "";
    }

    record Payload(List<String> images, List<InboundAttachment> attachments,
                   List<String> voiceTexts, boolean untranscribedVoice) {

        boolean empty() {
            return images.isEmpty() && attachments.isEmpty() && voiceTexts.isEmpty() && !untranscribedVoice;
        }

        int voiceCount() {
            return voiceTexts.size() + (untranscribedVoice ? 1 : 0);
        }

        /**
         * 拼进用户消息文本的语音段：有转写就写明转写；没有转写就明确说"听不到"，
         * 让模型如实回（不要猜、更不要编）。
         */
        String voiceSection() {
            if (voiceTexts.isEmpty() && !untranscribedVoice) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            if (!voiceTexts.isEmpty()) {
                if (voiceTexts.size() == 1) {
                    sb.append("\n【他发来的语音转写】").append(voiceTexts.getFirst());
                } else {
                    sb.append("\n【他发来几条语音，转写如下】");
                    for (int i = 0; i < voiceTexts.size(); i++) {
                        sb.append('\n').append(i + 1).append(". ").append(voiceTexts.get(i));
                    }
                }
            }
            if (untranscribedVoice) {
                sb.append("\n【他发来一条语音，但这条语音没有转写内容；你听不到具体说了什么，如实说明，不要编】");
            }
            return sb.toString();
        }
    }
}

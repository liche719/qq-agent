package com.liche.qqagent.agent;

import com.liche.qqagent.bilibili.BilibiliTool;
import com.liche.qqagent.channel.InboundAttachment;
import com.liche.qqagent.document.DocumentExtractionService;
import com.liche.qqagent.media.VideoFrameService;
import com.liche.qqagent.tool.ToolStatusService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 入站附件处理的纯判定与降级（2026-12-15 从 AgentOrchestrator 拆出后补的测试）。
 *
 * <p>视频抽帧、文档提取本身需要 ffmpeg/文档服务，这里只钉住可以被单测稳定覆盖的部分：
 * 视频识别、后缀推断、没装服务时的降级文案、分享视频预读的触发条件。
 */
class InboundAttachmentProcessorTest {

    private static InboundAttachmentProcessor processor(VideoFrameService frames, BilibiliTool bilibili) {
        return new InboundAttachmentProcessor(mock(ToolStatusService.class),
                mock(DocumentExtractionService.class), () -> frames, () -> bilibili);
    }

    @Test
    void recognizesVideoByContentTypeOrExtension() {
        InboundAttachmentProcessor processor = processor(null, null);
        assertTrue(processor.isVideoAttachment(new InboundAttachment("a.bin", "video/mp4", "http://x")));
        assertTrue(processor.isVideoAttachment(new InboundAttachment("clip.MOV", null, "http://x")));
        assertTrue(processor.isVideoAttachment(new InboundAttachment("v.webm", "application/octet-stream", "http://x")));
        assertFalse(processor.isVideoAttachment(new InboundAttachment("note.pdf", "application/pdf", "http://x")));
        assertFalse(processor.isVideoAttachment(new InboundAttachment("pic.jpg", "image/jpeg", "http://x")));
    }

    @Test
    void suffixComesFromNameThenFallsBackToContentType() {
        InboundAttachmentProcessor processor = processor(null, null);
        assertEquals(".mp4", processor.suffixOf(new InboundAttachment("clip.mp4", null, "http://x")));
        assertEquals(".mov", processor.suffixOf(new InboundAttachment("无后缀", "video/quicktime", "http://x")));
        assertEquals(".mp4", processor.suffixOf(new InboundAttachment("无后缀", "video/webm", "http://x")));
        // 名字里的点不构成合法后缀（太长）→ 用 content type
        assertEquals(".mp4", processor.suffixOf(new InboundAttachment("a.verylongname", "video/mp4", "http://x")));
    }

    @Test
    void missingVideoServiceDegradesToFailureMessage() {
        InboundAttachmentProcessor processor = processor(null, null);
        InboundAttachmentProcessor.VideoOutcome outcome =
                processor.readVideo(new InboundAttachment("v.mp4", "video/mp4", "http://x/v.mp4"));
        assertTrue(outcome.failed());
        assertTrue(outcome.note().contains("视频解析没启用"));
        assertTrue(outcome.images().isEmpty());
    }

    @Test
    void videoWithoutDownloadUrlIsRejectedBeforeTouchingService() {
        VideoFrameService frames = mock(VideoFrameService.class);
        InboundAttachmentProcessor processor = processor(frames, null);
        InboundAttachmentProcessor.VideoOutcome outcome =
                processor.readVideo(new InboundAttachment("v.mp4", "video/mp4", "  "));
        assertTrue(outcome.failed());
        assertTrue(outcome.note().contains("没有可下载的地址"));
    }

    @Test
    void prefetchOnlyTriggersForBilibiliCardWithTitleAndTool() {
        InboundAttachmentProcessor noTool = processor(null, null);
        assertNull(noTool.prefetchSharedVideo("他转发了一条 B 站视频《某标题》", "u1"));
        InboundAttachmentProcessor withTool = processor(null, mock(BilibiliTool.class));
        assertNull(withTool.prefetchSharedVideo("今天天气不错", "u1"));
        assertNull(withTool.prefetchSharedVideo("他转发了一条 B 站视频没有书名号", "u1"));
        assertNull(withTool.prefetchSharedVideo("他转发了一条 B 站视频《》", "u1"));
    }
}

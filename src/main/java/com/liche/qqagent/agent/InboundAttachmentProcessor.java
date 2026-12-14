package com.liche.qqagent.agent;

import com.liche.qqagent.bilibili.BilibiliTool;
import com.liche.qqagent.channel.InboundAttachment;
import com.liche.qqagent.document.DocumentExtractionException;
import com.liche.qqagent.document.DocumentExtractionService;
import com.liche.qqagent.document.ExtractedDocument;
import com.liche.qqagent.media.VideoFrameService;
import com.liche.qqagent.support.Texts;
import com.liche.qqagent.tool.ToolStatusService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * 入站附件处理（2026-12-15 从 {@code AgentOrchestrator} 拆出）。
 *
 * <p>三件事：直接/引用附件的文档提取、视频抽帧（变成喂给视觉模型的各帧图 + 说明）、
 * B 站分享卡片视频的系统预读。视频与 B 站服务都是可选依赖（setter 注入、可能为 null），
 * 所以这里用 {@link Supplier} 延迟读取调用方当前的值，不在构造时固化。
 */
final class InboundAttachmentProcessor {

    private static final Logger log = LoggerFactory.getLogger(InboundAttachmentProcessor.class);

    private final ToolStatusService toolStatusService;
    private final DocumentExtractionService documentExtractionService;
    private final Supplier<VideoFrameService> videoFrameService;
    private final Supplier<BilibiliTool> bilibiliTool;

    InboundAttachmentProcessor(ToolStatusService toolStatusService,
                               DocumentExtractionService documentExtractionService,
                               Supplier<VideoFrameService> videoFrameService,
                               Supplier<BilibiliTool> bilibiliTool) {
        this.toolStatusService = toolStatusService;
        this.documentExtractionService = documentExtractionService;
        this.videoFrameService = videoFrameService;
        this.bilibiliTool = bilibiliTool;
    }

    record DocumentBundle(List<ExtractedDocument> documents,
                          List<ExtractedDocument> directDocuments,
                          List<ExtractedDocument> quotedDocuments,
                          List<String> failures,
                          List<String> videoFrameImages,
                          List<String> videoNotes) {
    }

    /** 一个视频的读取结果：能喂给模型的帧图 + 给模型看的说明 + 是否算失败 */
    record VideoOutcome(List<String> images, String note, boolean failed) {

        static VideoOutcome failed(String note) {
            return new VideoOutcome(List.of(), note, true);
        }
    }

    // Extracts direct and quoted attachments while preserving their source lists.
    DocumentBundle extractDocuments(InboundMessageBatch batch) throws DocumentExtractionException {
        if (!batch.attachments().isEmpty() || !batch.quotedAttachments().isEmpty()) {
            toolStatusService.push("我正在读取你发来的文件…");
        }
        // 2026-10-17：视频单独走抽帧（见 VideoFrameService）。它会变成"几帧画面"交给视觉模型，
        // 而不是走文档通道——文档通道只认 PDF/DOCX/PPT，视频喂进去只会得到"[文件]"。
        List<InboundAttachment> directVideos = new ArrayList<>();
        List<InboundAttachment> quotedVideos = new ArrayList<>();
        List<InboundAttachment> directFiles = new ArrayList<>();
        List<InboundAttachment> quotedFiles = new ArrayList<>();
        for (InboundAttachment attachment : batch.attachments()) {
            (isVideoAttachment(attachment) ? directVideos : directFiles).add(attachment);
        }
        for (InboundAttachment attachment : batch.quotedAttachments()) {
            (isVideoAttachment(attachment) ? quotedVideos : quotedFiles).add(attachment);
        }

        // 2026-09-20：改成逐个兜住（服务内部不再整批抛）——一个文件读不了不影响其余文件，
        // 读不了的原因会带给模型，让它如实告诉用户是哪个文件、为什么。
        List<ExtractedDocument> direct = new ArrayList<>();
        List<ExtractedDocument> quoted = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        if (!directFiles.isEmpty()) {
            DocumentExtractionService.ExtractionResult result =
                    documentExtractionService.extractAll(directFiles);
            direct.addAll(result.documents());
            failures.addAll(result.failures());
        }
        if (!quotedFiles.isEmpty()) {
            DocumentExtractionService.ExtractionResult result =
                    documentExtractionService.extractAll(quotedFiles);
            quoted.addAll(result.documents());
            failures.addAll(result.failures());
        }

        List<String> frameImages = new ArrayList<>();
        List<String> videoNotes = new ArrayList<>();
        List<InboundAttachment> allVideos = new ArrayList<>(directVideos);
        allVideos.addAll(quotedVideos);
        for (InboundAttachment video : allVideos) {
            VideoOutcome outcome = readVideo(video);
            frameImages.addAll(outcome.images());
            if (outcome.note() != null && !outcome.note().isBlank()) {
                videoNotes.add(outcome.note());
            }
            if (outcome.failed() && !outcome.note().isBlank()) {
                failures.add(outcome.note());
            }
        }

        List<ExtractedDocument> all = new ArrayList<>(direct);
        all.addAll(quoted);
        return new DocumentBundle(all, direct, quoted, List.copyOf(failures),
                List.copyOf(frameImages), List.copyOf(videoNotes));
    }

    /** 视频：下载 → 抽帧 → 变成能喂给视觉模型的 data URL（2026-10-17 加） */
    VideoOutcome readVideo(InboundAttachment attachment) {
        String label = attachment.name() == null || attachment.name().isBlank()
                ? "（没有文件名的视频）" : attachment.name().trim();
        if (attachment.url() == null || attachment.url().isBlank()) {
            return VideoOutcome.failed(label + "：视频没有可下载的地址。");
        }
        VideoFrameService frames = videoFrameService.get();
        if (frames == null) {
            return VideoOutcome.failed(label + "：视频解析没启用。");
        }
        toolStatusService.push("我正在看这个视频…");
        java.nio.file.Path file = null;
        try {
            file = frames.download(attachment.url(), null, Long.MAX_VALUE, suffixOf(attachment));
            VideoFrameService.Result result = frames.extract(file);
            if (!result.usable()) {
                return VideoOutcome.failed(label + "：" + result.note());
            }
            List<String> images = new ArrayList<>();
            for (VideoFrameService.Frame frame : result.frames()) {
                images.add(frame.dataUrl());
            }
            StringBuilder note = new StringBuilder();
            note.append("【视频画面】他发来一个视频《").append(label).append("》，");
            if (result.duration() > 0) {
                note.append("时长约 ").append(Math.round(result.duration())).append(" 秒。");
            }
            note.append("下面附的 ").append(images.size()).append(" 张图是**这同一个视频里按时间顺序抽出的画面**")
                    .append("（大约在第 ")
                    .append(VideoFrameService.describeTimes(result.frames(), images.size()))
                    .append("），**不是几张独立的照片**。");
            if (result.note() != null && !result.note().isBlank()) {
                note.append(result.note());
            }
            note.append("你可以据此说画面里有什么、镜头怎么变；但**听不到声音**，"
                    + "快速闪过的东西和小字也可能看不清——需要这些细节时如实说，不要编。");
            return new VideoOutcome(images, note.toString(), false);
        } catch (Exception e) {
            log.warn("视频处理失败 name={} error={}", label, e.toString());
            return VideoOutcome.failed(label + "：视频这次没读成（" + shortReason(e) + "），可以让用户重新发一次。");
        } finally {
            VideoFrameService.deleteQuietly(file);
        }
    }

    boolean isVideoAttachment(InboundAttachment attachment) {
        String type = attachment.contentType() == null ? "" : attachment.contentType().toLowerCase(Locale.ROOT);
        if (type.startsWith("video/")) {
            return true;
        }
        String name = attachment.name() == null ? "" : attachment.name().toLowerCase(Locale.ROOT);
        return name.endsWith(".mp4") || name.endsWith(".mov") || name.endsWith(".m4v")
                || name.endsWith(".webm") || name.endsWith(".avi") || name.endsWith(".mkv");
    }

    String suffixOf(InboundAttachment attachment) {
        String name = attachment.name() == null ? "" : attachment.name().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.length() - dot <= 6) {
            String suffix = name.substring(dot);
            if (suffix.matches("\\.[a-z0-9]{2,5}")) {
                return suffix;
            }
        }
        String type = attachment.contentType() == null ? "" : attachment.contentType().toLowerCase(Locale.ROOT);
        return type.endsWith("quicktime") ? ".mov" : ".mp4";
    }

    private String shortReason(Exception e) {
        return Texts.errorReason(e, 80);
    }

    /**
     * 他转发的是视频卡片时，**系统先把它读完**再交给模型（2026-11-01）。
     *
     * <p>实测问题：卡片正文是平台渲染的碎片，模型虽然自己去读了视频，但回答时被上一轮话题带跑
     * （读到了内容，却回"明天推进 RAG 重排"）。所以这里不再把"读不读"交给模型判断：
     * 识别出是分享的视频卡片，就先读完，把结论作为这一轮的上下文，并明确告诉他
     * "这次只发了这条视频，别接着上一轮说"。
     */
    String prefetchSharedVideo(String content, String userId) {
        if (content == null || !content.startsWith("他转发了一条 B 站视频")) {
            return null;
        }
        BilibiliTool tool = bilibiliTool.get();
        if (tool == null) {
            return null;
        }
        int start = content.indexOf('《');
        int end = content.indexOf('》', start + 1);
        if (start < 0 || end <= start + 1) {
            return null;
        }
        String title = content.substring(start + 1, end).trim();
        if (title.isBlank()) {
            return null;
        }
        try {
            toolStatusService.push("我正在看这条视频…");
            var result = tool.readBilibiliVideo(title);
            if (result == null || !result.successful()) {
                return null;
            }
            log.info("分享卡片视频已由系统预读 user={} 标题={}", userId, title);
            return "【他刚转发的视频，已经替你读完了】\n" + result.content()
                    + "\n（他这次只发了这条视频、没有别的话：直接就这条视频回应他，别接着上一轮的话题往下说。）";
        } catch (RuntimeException exception) {
            log.warn("预读分享视频失败 user={} 标题={} 原因={}", userId, title, exception.getMessage());
            return null;
        }
    }
}

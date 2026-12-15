package com.liche.qqagent.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.channel.ProactiveDelivery;
import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.config.LlmScenario;
import com.liche.qqagent.user.UserProfile;
import com.liche.qqagent.user.UserProfileRepository;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 记忆周报 + 整理建议（2026-12-15 加；用户要的「每周回顾 + 长期整理」合成一个模块）。
 *
 * <p>每周一次：① 事实层 / 三层记忆体检数字；② 本周变更统计（memory_change_log）；
 * ③ 让模型在一堆"经历/任务"里挑出**语义重复**（相似度算法抓不到的，如 5 份"大三开学"经历）
 * 和**该升级为长期画像的 TASK**。低风险确定性的（汇总数字）只报告；
 * **语义合并 / 晋升只列建议、不自动改**——等用户在 /memory weekly 里确认（apply）才写库。
 *
 * <p>先干跑（dry-run）看格式，再定时投递；周报本身单独一张表，不污染记忆本体。
 */
@Service
public class MemoryWeeklyService {

    private static final Logger log = LoggerFactory.getLogger(MemoryWeeklyService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MM-dd");
    private static final String WEEKLY_OPERATOR = "WEEKLY";

    private final MemoryFactMaintenanceService factMaintenance;
    private final MemoryLayerMaintenanceService layerMaintenance;
    private final MemoryRepository memoryRepository;
    private final MemoryChangeLogRepository changeLogs;
    private final MemoryWeeklyReportRepository reports;
    private final ChatModel chatModel;
    private final ObjectMapper objectMapper;
    private final AlertProperties alertProperties;
    private final UserProfileRepository profileRepository;
    private final List<ChatChannel> channels;

    @Value("${memory.weekly-report-enabled:true}")
    private boolean enabled = true;
    /** 定时周报是否调用模型整理（关掉就只报体检数字） */
    @Value("${memory.weekly-report-llm:true}")
    private boolean llmEnabled = true;

    public MemoryWeeklyService(MemoryFactMaintenanceService factMaintenance,
                               MemoryLayerMaintenanceService layerMaintenance,
                               MemoryRepository memoryRepository,
                               MemoryChangeLogRepository changeLogs,
                               MemoryWeeklyReportRepository reports,
                               ChatModel chatModel,
                               ObjectMapper objectMapper,
                               AlertProperties alertProperties,
                               UserProfileRepository profileRepository,
                               List<ChatChannel> channels) {
        this.factMaintenance = factMaintenance;
        this.layerMaintenance = layerMaintenance;
        this.memoryRepository = memoryRepository;
        this.changeLogs = changeLogs;
        this.reports = reports;
        this.chatModel = chatModel;
        this.objectMapper = objectMapper;
        this.alertProperties = alertProperties;
        this.profileRepository = profileRepository;
        this.channels = channels;
    }

    /** 定时任务入口：生成 + 投递一条短消息；失败只记日志，不影响别的定时任务 */
    public void weeklyRun() {
        if (!enabled) {
            log.debug("记忆周报没开（memory.weekly-report-enabled=false）");
            return;
        }
        String owner = ownerUserId();
        if (owner.isBlank()) {
            log.debug("记忆周报没有归属人（ALERT_QQ_OPENID 未配置），跳过");
            return;
        }
        try {
            Map<String, Object> report = publish(owner, llmEnabled);
            log.info("记忆周报已生成 user={} 摘要={}", owner, report.get("summary"));
        } catch (RuntimeException exception) {
            log.warn("记忆周报失败：{}", exception.getMessage());
        }
    }

    /**
     * 只读生成（干跑）：不投递，但落一行 DRY_RUN 方便面板/接口看。
     */
    public Map<String, Object> generateDryRun(String userId, boolean useLlm) {
        return generate(userId, useLlm, MemoryWeeklyReport.KIND_DRY_RUN);
    }

    /** 生成并投递短消息，落一行 DELIVERED（投递失败也保留行，delivered=false） */
    public Map<String, Object> publish(String userId, boolean useLlm) {
        Map<String, Object> report = generate(userId, useLlm, MemoryWeeklyReport.KIND_DELIVERED);
        String summary = String.valueOf(report.getOrDefault("summary", ""));
        String id = String.valueOf(report.get("reportId"));
        MemoryWeeklyReport row = reports.findById(Long.parseLong(id)).orElse(null);
        boolean delivered = false;
        try {
            UserProfile profile = profileRepository.findById(userId).orElse(null);
            if (profile != null) {
                delivered = ProactiveDelivery.send(channels, profile, userId, summary);
            }
        } catch (RuntimeException exception) {
            log.warn("记忆周报投递失败：{}", exception.getMessage());
        }
        if (row != null) {
            row.setDelivered(delivered);
            row.setDeliveredAt(delivered ? LocalDateTime.now() : null);
            reports.save(row);
        }
        report.put("delivered", delivered);
        return report;
    }

    private Map<String, Object> generate(String userId, boolean useLlm, String kind) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime since = now.minusDays(7);
        Map<String, Object> facts = factMaintenance.audit();
        Map<String, Object> layers = layerMaintenance.audit();
        Map<String, Integer> byAction = changeCountsSince(userId, since);

        List<Memory> experiences = activeOfKind(userId, Memory.KIND_EXPERIENCE);
        List<Memory> tasks = activeOfKind(userId, Memory.KIND_TASK);

        List<Map<String, Object>> duplicateGroups = new ArrayList<>();
        List<Map<String, Object>> promoteToProfile = new ArrayList<>();
        String suggestionNote = null;
        if (useLlm && chatModel != null && (!experiences.isEmpty() || !tasks.isEmpty())) {
            try {
                String raw = LlmScenario.run(LlmScenario.EXTRACT,
                        () -> chatModel.chat(buildPrompt(experiences, tasks)));
                Map<String, Object> parsed = parseProposals(raw, experiences, tasks);
                duplicateGroups = castList(parsed.get("duplicateGroups"));
                promoteToProfile = castList(parsed.get("promoteToProfile"));
            } catch (RuntimeException exception) {
                suggestionNote = "整理建议生成失败：" + clip(exception.getMessage(), 120);
                log.warn("记忆周报整理建议失败：{}", exception.getMessage());
            }
        }

        Map<String, Object> suggestions = new LinkedHashMap<>();
        suggestions.put("duplicateGroups", duplicateGroups);
        suggestions.put("promoteToProfile", promoteToProfile);
        if (suggestionNote != null) {
            suggestions.put("note", suggestionNote);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("userId", userId);
        report.put("generatedAt", now.toString());
        report.put("since", since.toString());
        Map<String, Object> changeSummary = new LinkedHashMap<>();
        changeSummary.put("total", byAction.values().stream().mapToInt(Integer::intValue).sum());
        changeSummary.put("byAction", byAction);
        report.put("changes", changeSummary);
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("facts", trimFacts(facts));
        audit.put("layers", trimLayers(layers));
        report.put("audit", audit);
        report.put("suggestions", suggestions);

        String summary = buildSummary(report);
        report.put("summary", summary);

        MemoryWeeklyReport row = new MemoryWeeklyReport();
        row.setUserId(userId);
        row.setKind(kind);
        row.setSummary(clip(summary, 4000));
        row.setReportJson(writeJson(report));
        row.setCreatedAt(now);
        MemoryWeeklyReport saved = reports.save(row);
        report.put("reportId", saved.getId());
        return report;
    }

    private List<Memory> activeOfKind(String userId, String kind) {
        return memoryRepository.findByUserIdAndKindOrderByUpdatedAtDesc(userId, kind).stream()
                .filter(memory -> memory != null
                        && MemoryStatus.ACTIVE.name().equals(memory.getStatus()))
                .toList();
    }

    private Map<String, Integer> changeCountsSince(String userId, LocalDateTime since) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (MemoryChangeLog entry : changeLogs.findByUserIdOrderByCreatedAtDesc(userId,
                PageRequest.of(0, 200))) {
            if (entry == null || entry.getCreatedAt() == null || entry.getCreatedAt().isBefore(since)) {
                continue;
            }
            String action = entry.getAction() == null || entry.getAction().isBlank() ? "?" : entry.getAction();
            counts.merge(action, 1, Integer::sum);
        }
        return counts;
    }

    private static Map<String, Object> trimFacts(Map<String, Object> facts) {
        Map<String, Object> trimmed = new LinkedHashMap<>();
        if (facts != null) {
            trimmed.put("activeFacts", facts.get("activeFacts"));
            trimmed.put("duplicateSubjects", sizeOf(facts.get("duplicateSubjects")));
            trimmed.put("validToExpiredButActive", sizeOf(facts.get("validToExpiredButActive")));
            trimmed.put("timeBoundActive", sizeOf(facts.get("timeBoundActive")));
            trimmed.put("orphanSubjects", sizeOf(facts.get("orphanSubjects")));
        }
        return trimmed;
    }

    private static Map<String, Object> trimLayers(Map<String, Object> layers) {
        Map<String, Object> trimmed = new LinkedHashMap<>();
        if (layers != null) {
            trimmed.put("activeByKind", layers.get("activeByKind"));
            trimmed.put("profileWithoutCategory", layers.get("profileWithoutCategory"));
            trimmed.put("taskWithoutValidUntil", sizeOf(layers.get("taskWithoutValidUntil")));
            trimmed.put("staleTasks", sizeOf(layers.get("staleTasks")));
            trimmed.put("experienceDuplicateGroups", sizeOf(layers.get("experienceDuplicateGroups")));
        }
        return trimmed;
    }

    private static int sizeOf(Object value) {
        return value instanceof java.util.Collection<?> collection ? collection.size() : 0;
    }

    /** 给模型看的两份候选清单：经历 + 任务（各截到 100 字）。包内可见：单测要验证提示词结构。 */
    String buildPrompt(List<Memory> experiences, List<Memory> tasks) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是记忆整理助手。下面是我保存的两类记忆，每行「类型+编号: 内容」：\n\n");
        sb.append("A) 经历（EXPERIENCE）——带情节的经历/事件记录：\n");
        for (Memory memory : experiences) {
            sb.append("E").append(memory.getId()).append(": ").append(clip(memory.getContent(), 100)).append('\n');
        }
        sb.append("\nB) 任务/中期事项（TASK）：\n");
        for (Memory memory : tasks) {
            sb.append("T").append(memory.getId()).append(": ").append(clip(memory.getContent(), 100)).append('\n');
        }
        sb.append("""

                请做两件事：
                1) 在 A) 里找出**同一段经历被记了多次**的组（意思几乎一样，只是措辞/详略有差别）：
                   keep=保留最完整的那一条的编号，drop=其余要合并掉的编号；
                2) 在 B) 里找出**其实属于长期画像**的条目（身份、长期目标、稳定偏好、重要关系、对助手的长期要求）：
                   输出 id —— 一次性事务、已经过期的事不要提。

                规则：不确定就不提；只是相关但不同的事不要合并；编号必须来自上面的列表（E/T 后面的数字）。
                只输出 JSON，不要解释、不要代码块：
                {"duplicateGroups":[{"keep":108,"drop":[104],"reason":"同一段经历"}],"promoteToProfile":[{"id":33,"reason":"长期偏好"}]}
                """);
        return sb.toString();
    }

    /**
     * 解析并校验模型的整理建议：编号必须真实存在、类型匹配、不重复；keep 不能在 drop 里。
     * 坏掉/越界的条目一律丢弃（宁少勿错——这些建议之后可以被人确认后落库）。
     */
    Map<String, Object> parseProposals(String raw, List<Memory> experiences, List<Memory> tasks) {
        Set<Long> experienceIds = new LinkedHashSet<>();
        for (Memory memory : experiences) {
            experienceIds.add(memory.getId());
        }
        Set<Long> taskIds = new LinkedHashSet<>();
        for (Memory memory : tasks) {
            taskIds.add(memory.getId());
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        List<Map<String, Object>> promotes = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("duplicateGroups", groups);
        result.put("promoteToProfile", promotes);
        if (raw == null || raw.isBlank()) {
            return result;
        }
        String text = raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return result;
        }
        try {
            JsonNode root = objectMapper.readTree(text.substring(start, end + 1));
            Set<Long> claimed = new LinkedHashSet<>();
            for (JsonNode node : root.path("duplicateGroups")) {
                long keep = node.path("keep").asLong(0);
                if (!experienceIds.contains(keep) || !claimed.add(keep)) {
                    continue;
                }
                List<Long> drop = new ArrayList<>();
                for (JsonNode d : node.path("drop")) {
                    long id = d.asLong(0);
                    if (id != keep && experienceIds.contains(id) && claimed.add(id)) {
                        drop.add(id);
                    }
                }
                if (drop.isEmpty()) {
                    continue;
                }
                Map<String, Object> group = new LinkedHashMap<>();
                group.put("keep", keep);
                group.put("drop", drop);
                group.put("reason", clip(node.path("reason").asText(""), 120));
                groups.add(group);
            }
            for (JsonNode node : root.path("promoteToProfile")) {
                long id = node.path("id").asLong(0);
                if (!taskIds.contains(id) || !claimed.add(id)) {
                    continue;
                }
                Map<String, Object> promote = new LinkedHashMap<>();
                promote.put("id", id);
                promote.put("reason", clip(node.path("reason").asText(""), 120));
                promotes.add(promote);
            }
        } catch (Exception exception) {
            log.warn("记忆周报整理建议解析失败：{}", exception.getMessage());
        }
        return result;
    }

    /** 短消息正文：给用户看的周报（尽量短，细节留 report_json / /memory weekly） */
    @SuppressWarnings("unchecked")
    String buildSummary(Map<String, Object> report) {
        LocalDateTime generatedAt = LocalDateTime.parse(String.valueOf(report.get("generatedAt")));
        LocalDateTime since = LocalDateTime.parse(String.valueOf(report.get("since")));
        Map<String, Object> changes = (Map<String, Object>) report.getOrDefault("changes", Map.of());
        Map<String, Integer> byAction = (Map<String, Integer>) changes.getOrDefault("byAction", Map.of());
        Map<String, Object> audit = (Map<String, Object>) report.getOrDefault("audit", Map.of());
        Map<String, Object> facts = (Map<String, Object>) audit.getOrDefault("facts", Map.of());
        Map<String, Object> layers = (Map<String, Object>) audit.getOrDefault("layers", Map.of());
        Map<String, Object> suggestions = (Map<String, Object>) report.getOrDefault("suggestions", Map.of());

        StringBuilder sb = new StringBuilder();
        sb.append("📒 本周记忆周报（").append(since.format(DAY)).append(" ~ ").append(generatedAt.format(DAY)).append("）\n");
        int total = changes.getOrDefault("total", 0) instanceof Number n ? n.intValue() : 0;
        if (total == 0) {
            sb.append("- 本周没有记忆变动\n");
        } else {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : byAction.entrySet()) {
                parts.add(entry.getKey() + " " + entry.getValue());
            }
            sb.append("- 本周变动：").append(String.join("，", parts)).append("\n");
        }
        sb.append("- 事实层：有效 ").append(facts.getOrDefault("activeFacts", 0))
                .append(" 条（重复 ").append(facts.getOrDefault("duplicateSubjects", 0))
                .append("、过期仍有效 ").append(facts.getOrDefault("validToExpiredButActive", 0))
                .append("、超时词 ").append(facts.getOrDefault("timeBoundActive", 0)).append("）\n");
        sb.append("- 任务/经历：缺有效期 ").append(layers.getOrDefault("taskWithoutValidUntil", 0))
                .append("、久未更新 ").append(layers.getOrDefault("staleTasks", 0))
                .append("、近似重复经历 ").append(layers.getOrDefault("experienceDuplicateGroups", 0)).append(" 组\n");
        List<?> groups = (List<?>) suggestions.getOrDefault("duplicateGroups", List.of());
        List<?> promotes = (List<?>) suggestions.getOrDefault("promoteToProfile", List.of());
        if (!groups.isEmpty() || !promotes.isEmpty()) {
            sb.append("- 整理建议：合并重复经历 ").append(groups.size())
                    .append(" 组；晋升长期画像 ").append(promotes.size()).append(" 条\n")
                    .append("  回复 `/memory weekly` 看详情，确认后 `/memory weekly apply` 应用；不应用就忽略。");
        } else if (suggestions.get("note") != null) {
            sb.append("- 整理建议：").append(suggestions.get("note")).append("\n");
        } else {
            sb.append("- 整理建议：暂无");
        }
        return sb.toString().trim();
    }

    /** 最近一期周报（解析后的 Map，附 id/kind/delivered/应用状态）；没有返回 null */
    public Map<String, Object> latest(String userId) {
        MemoryWeeklyReport row = reports.findTopByUserIdOrderByCreatedAtDesc(userId).orElse(null);
        if (row == null) {
            return null;
        }
        Map<String, Object> result = readReport(row);
        result.put("reportId", row.getId());
        result.put("kind", row.getKind());
        result.put("delivered", row.isDelivered());
        result.put("appliedAt", row.getAppliedAt() == null ? "" : row.getAppliedAt().toString());
        return result;
    }

    /** 聊天命令 /memory weekly 的文本：最近一期摘要 + 建议清单（带编号与短内容，方便确认） */
    public String latestText(String userId) {
        MemoryWeeklyReport row = reports.findTopByUserIdOrderByCreatedAtDesc(userId).orElse(null);
        if (row == null) {
            return "还没有记忆周报。周报每周日晚自动生成。";
        }
        Map<String, Object> report = readReport(row);
        StringBuilder sb = new StringBuilder();
        sb.append(report.getOrDefault("summary", "（空）")).append('\n');
        @SuppressWarnings("unchecked")
        Map<String, Object> suggestions = (Map<String, Object>) report.getOrDefault("suggestions", Map.of());
        List<Map<String, Object>> groups = castList(suggestions.get("duplicateGroups"));
        List<Map<String, Object>> promotes = castList(suggestions.get("promoteToProfile"));
        if (!groups.isEmpty()) {
            sb.append("\n可合并的重复经历：");
            for (Map<String, Object> group : groups) {
                sb.append("\n  keep #").append(group.get("keep")).append(" ← 合并 ")
                        .append(group.get("drop")).append("（").append(group.get("reason")).append("）");
            }
        }
        if (!promotes.isEmpty()) {
            sb.append("\n可晋升为长期画像：");
            for (Map<String, Object> promote : promotes) {
                Memory memory = memoryRepository.findById(((Number) promote.get("id")).longValue()).orElse(null);
                sb.append("\n  #").append(promote.get("id")).append("：")
                        .append(memory == null ? "（已不存在）" : clip(memory.getContent(), 60))
                        .append("（").append(promote.get("reason")).append("）");
            }
        }
        if (!groups.isEmpty() || !promotes.isEmpty()) {
            sb.append("\n确认后发送 /memory weekly apply 应用建议；不应用就忽略。");
        }
        if (row.getAppliedAt() != null) {
            sb.append("\n（这份周报的建议已于 ").append(row.getAppliedAt().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")))
                    .append(" 应用）");
        }
        return sb.toString();
    }

    /** 应用最近一期周报里的整理建议（只改建议里列出的条目；语义合并/晋升不会自动发生） */
    @Transactional
    public Map<String, Object> applyLatest(String userId) {
        MemoryWeeklyReport row = reports.findTopByUserIdOrderByCreatedAtDesc(userId).orElse(null);
        if (row == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("merged", 0);
            empty.put("promoted", 0);
            empty.put("message", "还没有周报");
            return empty;
        }
        if (row.getAppliedAt() != null) {
            Map<String, Object> already = new LinkedHashMap<>();
            already.put("merged", 0);
            already.put("promoted", 0);
            already.put("message", "最近一期周报的建议已经应用过了");
            return already;
        }
        Map<String, Object> report = readReport(row);
        @SuppressWarnings("unchecked")
        Map<String, Object> suggestions = (Map<String, Object>) report.getOrDefault("suggestions", Map.of());
        List<Map<String, Object>> groups = castList(suggestions.get("duplicateGroups"));
        List<Map<String, Object>> promotes = castList(suggestions.get("promoteToProfile"));
        LocalDateTime now = LocalDateTime.now();
        int merged = 0;
        int promoted = 0;

        for (Map<String, Object> group : groups) {
            long keepId = ((Number) group.get("keep")).longValue();
            Memory keep = memoryRepository.findById(keepId).orElse(null);
            if (keep == null || !userId.equals(keep.getUserId())
                    || !MemoryStatus.ACTIVE.name().equals(keep.getStatus())
                    || !Memory.KIND_EXPERIENCE.equals(keep.getKind())) {
                continue;
            }
            List<?> drops = group.get("drop") instanceof List<?> list ? list : List.of();
            for (Object dropValue : drops) {
                long dropId = ((Number) dropValue).longValue();
                if (dropId == keepId) {
                    continue;
                }
                Memory drop = memoryRepository.findById(dropId).orElse(null);
                if (drop == null || !userId.equals(drop.getUserId())
                        || !MemoryStatus.ACTIVE.name().equals(drop.getStatus())
                        || !Memory.KIND_EXPERIENCE.equals(drop.getKind())) {
                    continue;
                }
                drop.setStatus(MemoryStatus.SUPERSEDED.name());
                drop.setSupersededById(keepId);
                drop.setUpdatedAt(now);
                memoryRepository.save(drop);
                changeLogs.save(new MemoryChangeLog(userId, "SUPERSEDE", Memory.KIND_EXPERIENCE, dropId,
                        drop.getContent(), keep.getContent(),
                        "记忆周报整理建议：近似重复经历合并（保留 #" + keepId + "）", WEEKLY_OPERATOR));
                merged++;
            }
        }
        for (Map<String, Object> promote : promotes) {
            long id = ((Number) promote.get("id")).longValue();
            Memory memory = memoryRepository.findById(id).orElse(null);
            if (memory == null || !userId.equals(memory.getUserId())
                    || !MemoryStatus.ACTIVE.name().equals(memory.getStatus())
                    || !Memory.KIND_TASK.equals(memory.getKind())) {
                continue;
            }
            String beforeKind = memory.getKind();
            memory.setKind(Memory.KIND_PROFILE);
            memory.setAlwaysInject(true);
            memory.setPriority(null);
            if (memory.getCategory() == null || memory.getCategory().isBlank()) {
                memory.setCategory(ProfileCategoryGuesser.guess(memory.getContent()));
            }
            memory.setLastConfirmedAt(now);
            memory.setUpdatedAt(now);
            memoryRepository.save(memory);
            changeLogs.save(new MemoryChangeLog(userId, "PROMOTE", beforeKind, id,
                    memory.getContent(), memory.getContent(),
                    "记忆周报整理建议：升级为长期画像（" + clip(String.valueOf(promote.get("reason")), 60) + "）",
                    WEEKLY_OPERATOR));
            promoted++;
        }
        row.setAppliedAt(now);
        reports.save(row);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("merged", merged);
        result.put("promoted", promoted);
        result.put("message", "已应用周报建议：合并 " + merged + " 条重复经历，晋升 " + promoted + " 条为长期画像");
        return result;
    }

    private Map<String, Object> readReport(MemoryWeeklyReport row) {
        Map<String, Object> parsed = null;
        try {
            if (row.getReportJson() != null) {
                parsed = objectMapper.readValue(row.getReportJson(), Map.class);
            }
        } catch (Exception exception) {
            log.warn("记忆周报 JSON 解析失败 id={}: {}", row.getId(), exception.getMessage());
        }
        if (parsed == null) {
            parsed = new LinkedHashMap<>();
            parsed.put("summary", row.getSummary() == null ? "" : row.getSummary());
        }
        return parsed;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object value) {
        if (value instanceof List<?> list) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    result.add((Map<String, Object>) map);
                }
            }
            return result;
        }
        return List.of();
    }

    private String ownerUserId() {
        String openid = alertProperties == null ? null : alertProperties.getQqOpenid();
        return openid == null ? "" : openid.trim();
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, Math.max(0, max - 1)) + "…";
    }

    public boolean isEnabled() {
        return enabled;
    }
}

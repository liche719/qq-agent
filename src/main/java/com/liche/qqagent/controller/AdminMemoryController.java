package com.liche.qqagent.controller;

import com.liche.qqagent.config.AlertProperties;
import com.liche.qqagent.memory.MemoryChangeLog;
import com.liche.qqagent.memory.MemoryChangeLogRepository;
import com.liche.qqagent.memory.MemoryExtractionRun;
import com.liche.qqagent.memory.MemoryExtractionRunRepository;
import com.liche.qqagent.memory.MemoryExtractionScheduler;
import com.liche.qqagent.memory.MemoryFactService;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「记忆」页签（descriptor 面板，2026-09-17）。
 *
 * <p>回答两个以前只能靠翻日志猜的问题：**① 提取到底跑没跑成功、为什么什么都没写**（{@code memory_extraction_run} 审计），
 * **② 最近到底写了哪些记忆**（{@code memory_change_log} 留痕）。
 *
 * <p>2026-09-18 加了「立刻提取一次」（`POST /extract`，走调度器同一条路）与按 subject 聚合的**事实卡片**。
 * 其余仍然只读：编辑记忆一律走工具/对话（见 docs/memory-hybrid-plan.md，写入路径要共用同一道质量闸）。
 */
@RestController
@RequestMapping("/api/admin/memory")
public class AdminMemoryController {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");

    private final MemoryExtractionRunRepository runs;
    private final MemoryChangeLogRepository changeLogs;
    private final MemoryFactService factService;
    private final MemoryExtractionScheduler extractionScheduler;
    private final AlertProperties alertProperties;
    /** 注入预览用：走和线上完全相同的注入规则 */
    private final com.liche.qqagent.agent.MemoryLoader memoryLoader;
    private final com.liche.qqagent.memory.MemoryService memoryService;
    /** 事实层体检与修复（2026-12-15） */
    private final com.liche.qqagent.memory.MemoryFactMaintenanceService factMaintenance;
    /** 画像/经历/任务三层体检与修复（2026-12-15） */
    private final com.liche.qqagent.memory.MemoryLayerMaintenanceService layerMaintenance;
    /** 记忆周报 + 整理建议（2026-12-15） */
    private final com.liche.qqagent.memory.MemoryWeeklyService weeklyService;

    public AdminMemoryController(MemoryExtractionRunRepository runs,
                                 MemoryChangeLogRepository changeLogs,
                                 MemoryFactService factService,
                                 MemoryExtractionScheduler extractionScheduler,
                                 AlertProperties alertProperties,
                                 com.liche.qqagent.agent.MemoryLoader memoryLoader,
                                 com.liche.qqagent.memory.MemoryService memoryService,
                                 com.liche.qqagent.memory.MemoryFactMaintenanceService factMaintenance,
                                 com.liche.qqagent.memory.MemoryLayerMaintenanceService layerMaintenance,
                                 com.liche.qqagent.memory.MemoryWeeklyService weeklyService) {
        this.runs = runs;
        this.changeLogs = changeLogs;
        this.factService = factService;
        this.extractionScheduler = extractionScheduler;
        this.alertProperties = alertProperties;
        this.memoryLoader = memoryLoader;
        this.memoryService = memoryService;
        this.factMaintenance = factMaintenance;
        this.layerMaintenance = layerMaintenance;
        this.weeklyService = weeklyService;
    }

    /**
     * 记忆注入预览（2026-12-12，只读）：**这一轮到底会带哪几条进上下文**。
     *
     * <p>为什么要它：生产上有 264 条 Active 记忆，而每轮的注入名额是 core 16 条 / work 15 条。
     * 也就是说绝大多数记忆**永远不会出现**，但这件事在界面上完全看不见——"它怎么把我忘了"
     * 就成了玄学。这里把同一套注入规则跑一遍，把选中和落选的都摆出来。
     *
     * <p>参数 {@code query} 不给就按"无当前问题"处理（等价于冷启动那一轮）。
     */
    @GetMapping("/preview")
    public Map<String, Object> preview(@RequestParam("userId") String userId,
                                       @RequestParam(value = "query", required = false) String query) {
        com.liche.qqagent.agent.MemoryLoader.LoadedMemory loaded =
                memoryLoader.load(userId, query == null ? "" : query);
        long profileTotal = memoryService.listAlwaysInject(userId).size();
        List<com.liche.qqagent.memory.Memory> allProfile =
                memoryService.listByKind(userId, com.liche.qqagent.memory.Memory.KIND_PROFILE);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("query", query == null ? "" : query);
        payload.put("coreSection", loaded.coreSection());
        payload.put("workSection", loaded.workSection());
        payload.put("coreChars", loaded.coreSection() == null ? 0 : loaded.coreSection().length());
        payload.put("workChars", loaded.workSection() == null ? 0 : loaded.workSection().length());
        payload.put("alwaysInjectTotal", profileTotal);
        payload.put("profileRowsTotal", allProfile.size());
        payload.put("coreInjectedLines", countLines(loaded.coreSection()));
        payload.put("workInjectedLines", countLines(loaded.workSection()));
        // 类别分布（2026-12-12）：生产上 87 条画像的 category 全为空，这里用关键词规则**猜**一遍，
        // 让人先看清"如果按类分层，大概会分成什么样"——猜测不写库，改了规则刷新就重算。
        Map<String, Integer> guessed = new LinkedHashMap<>();
        long withCategory = 0;
        for (com.liche.qqagent.memory.Memory memory : allProfile) {
            guessed.merge(com.liche.qqagent.memory.ProfileCategoryGuesser.guess(memory.getContent()), 1,
                    Integer::sum);
            if (memory.getCategory() != null && !memory.getCategory().isBlank()) {
                withCategory++;
            }
        }
        payload.put("profileWithRealCategory", withCategory);
        payload.put("profileCategoryGuess", guessed);
        return payload;
    }

    private static int countLines(String section) {
        if (section == null || section.isBlank()) {
            return 0;
        }
        return (int) section.lines().filter(line -> !line.isBlank()).count();
    }

    /** 今天的提取账：跑了几次、空了几次、花了多少、最近一次为什么空 */
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        LocalDateTime today = LocalDate.now().atStartOfDay();
        List<MemoryExtractionRun> all = runs.findByCreatedAtAfterOrderByCreatedAtDesc(today);
        int empty = 0;
        int failed = 0;
        double cost = 0d;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        for (MemoryExtractionRun run : all) {
            cost += run.getCostYuan() == null ? 0d : run.getCostYuan().doubleValue();
            if (run.getSkipReason() != null) {
                reasons.merge(run.getSkipReason(), 1, Integer::sum);
                if ("FAILED".equals(run.getSkipReason())) {
                    failed++;
                } else {
                    empty++;
                }
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("今日提取", all.size() + " 次"));
        rows.add(row("其中空跑", empty + " 次（跳过 " + skipDetail(reasons) + "）"));
        rows.add(row("失败", failed + " 次"));
        rows.add(row("今日提取花费", String.format("%.4f 元", cost)));
        rows.add(row("今日写入记忆", todayWrites(today) + " 条"));
        if (!ownerUserId().isBlank()) {
            rows.add(row("事实（会变的信息）", factService.countActive(ownerUserId()) + " 条有效，缺向量 "
                    + missingVectors() + " 条"));
        }
        if (!all.isEmpty()) {
            MemoryExtractionRun last = all.get(0);
            rows.add(row("最近一次", last.getCreatedAt().format(STAMP)
                    + (last.getSkipReason() == null ? "（正常跑完）" : "（" + last.getSkipReason() + "）")));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        return result;
    }

    /** 提取记录：每次都留一行（含跳过与失败） */
    @GetMapping("/runs")
    public Map<String, Object> runs(@RequestParam(defaultValue = "50") int limit) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (MemoryExtractionRun run : bounded(limit)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("time", run.getCreatedAt() == null ? "-" : run.getCreatedAt().format(STAMP));
            item.put("trigger", trigger(run.getTriggerSource()));
            item.put("window", run.getWindowTurns() + " 轮 / " + run.getWindowChars() + " 字");
            item.put("verdict", run.getVerdictJson() == null ? "-" : run.getVerdictJson());
            // 实际落库清单（按操作计数）。和上面的 verdict（模型提议）对着看才知道提取质量：
            // 提议了 5 条为什么只落 1 条、更新类为什么从不落库，都靠这两栏对照（2026-10-09 补）
            item.put("written", run.getWrittenIds() == null || run.getWrittenIds().isBlank()
                    ? "无" : run.getWrittenIds());
            item.put("reason", run.getSkipReason() == null ? "—" : reason(run.getSkipReason()));
            item.put("tokens", (run.getPromptTokens() == null ? 0 : run.getPromptTokens()) + " / "
                    + (run.getCompletionTokens() == null ? 0 : run.getCompletionTokens())
                    + (run.getReasoningTokens() == null || run.getReasoningTokens() == 0
                    ? "" : "（思考 " + run.getReasoningTokens() + "）"));
            item.put("cost", String.format("%.4f 元", run.getCostYuan() == null ? 0d : run.getCostYuan().doubleValue()));
            item.put("duration", (run.getDurationMs() == null ? 0 : run.getDurationMs()) + " ms");
            rows.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        return result;
    }

    /** 最近写入的记忆（来自变更留痕；内容为空 = 用户遗忘后的无正文事件） */
    @GetMapping("/writes")
    public Map<String, Object> writes(@RequestParam(defaultValue = "50") int limit) {
        String userId = ownerUserId();
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!userId.isBlank()) {
            for (MemoryChangeLog entry : changeLogs.findByUserIdOrderByCreatedAtDesc(userId,
                    PageRequest.of(0, Math.max(1, Math.min(100, limit))))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("time", entry.getCreatedAt() == null ? "-" : entry.getCreatedAt().format(STAMP));
                item.put("action", action(entry.getAction()));
                item.put("layer", layer(entry.getLayer()));
                item.put("content", content(entry));
                item.put("operator", operator(entry.getOperator()));
                item.put("reason", entry.getReason() == null ? "—" : entry.getReason());
                rows.add(item);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        return result;
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 事实卡片（v2，2026-09-18）：**按"这件事"聚合**成一行，一眼看出它现在以为的课表/安排是什么。
     * 同一个属性有图片基线又有用户补丁时，行里会写成 `教室 506（图上写的是 303）`。
     */
    @GetMapping("/facts")
    public Map<String, Object> facts(@RequestParam(defaultValue = "80") int limit) {
        String userId = ownerUserId();
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!userId.isBlank()) {
            for (MemoryFactService.FactCard card : factService.cards(userId, Math.max(1, Math.min(200, limit)))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("subject", clip(card.subject(), 40));
                item.put("values", clip(card.valuesText(), 200));
                item.put("sources", card.sourcesText());
                item.put("count", card.factCount() + " 条");
                item.put("vector", card.hasVector() ? "有" : "无");
                item.put("updated", card.updatedAt() == null ? "-" : card.updatedAt().format(STAMP));
                rows.add(item);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        return result;
    }

    /** 面板按钮：立刻整理一次记忆（不等"满 15 条"或"拖过 6 小时"） */
    /**
     * 提取质量指标（2026-10-26，P0-2 埋点）：不新增表，直接从已有的审计行里解析
     * {@code verdict_json}（提议，"facts=4"）和 {@code written_ids}（落库，"事实条数=3"）。
     *
     * <p>回答的问题：每 100 轮对话到底沉淀多少事实？有多少次提取是"零产出"？花了多少钱？
     */
    @GetMapping("/quality")
    public Map<String, Object> quality(@RequestParam(defaultValue = "7") int days) {
        int span = Math.max(1, Math.min(90, days));
        List<MemoryExtractionRun> recent = this.runs.findByCreatedAtAfterOrderByCreatedAtDesc(
                LocalDateTime.now().minusDays(span));
        long total = recent.size();
        long failed = 0;
        long zeroFacts = 0;
        long proposedSum = 0;
        long writtenSum = 0;
        long turnsSum = 0;
        double costSum = 0;
        for (MemoryExtractionRun run : recent) {
            if ("FAILED".equalsIgnoreCase(run.getSkipReason())) {
                failed++;
                continue;
            }
            int proposed = extractCount(run.getVerdictJson(), "facts=");
            int written = extractCount(run.getWrittenIds(), "事实条数=");
            proposedSum += proposed;
            writtenSum += written;
            if (proposed == 0 && written == 0) {
                zeroFacts++;
            }
            turnsSum += Math.max(0, run.getWindowTurns());
            costSum += run.getCostYuan() == null ? 0 : run.getCostYuan().doubleValue();
        }
        long counted = Math.max(1, total - failed);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("days", span);
        result.put("runs", total);
        result.put("failed", failed);
        result.put("zeroFactRuns", zeroFacts);
        result.put("zeroFactRatio", String.format("%.0f%%", zeroFacts * 100.0 / counted));
        result.put("factsProposed", proposedSum);
        result.put("factsWritten", writtenSum);
        result.put("factsPer100Turns", turnsSum == 0 ? "0" : String.format("%.1f", writtenSum * 100.0 / turnsSum));
        result.put("costYuan", String.format("%.3f", costSum));
        result.put("costPerRun", total == 0 ? "0" : String.format("%.4f", costSum / total));
        return result;
    }

    /** 从 "core=1 work=0 facts=4" / "新增情景记忆=1,事实条数=3" 里抠出某个键的数字 */
    private static int extractCount(String text, String key) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int at = text.indexOf(key);
        if (at < 0) {
            return 0;
        }
        int i = at + key.length();
        int start = i;
        while (i < text.length() && Character.isDigit(text.charAt(i))) {
            i++;
        }
        if (i == start) {
            return 0;
        }
        try {
            return Integer.parseInt(text.substring(start, i));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    /**
     * 给空 category 的画像补类别（2026-12-14）。
     *
     * <p>默认 **dry-run**（{@code apply=false}）：只返回"会分成什么样"，不写库。
     * 确认分布合理后再传 {@code apply=true}。
     */
    /**
     * 生成一期记忆周报（2026-12-15）。默认 dry-run：只生成落库不投递；{@code publish=true} 才主动发一条短消息。
     */
    @PostMapping("/weekly/generate")
    public Map<String, Object> weeklyGenerate(@RequestParam(value = "useLlm", defaultValue = "true") boolean useLlm,
                                              @RequestParam(value = "publish", defaultValue = "false") boolean publish) {
        String userId = ownerUserId();
        if (userId.isBlank()) {
            return Map.of("accepted", false, "message", "没配「归属人 openid」（ALERT_QQ_OPENID），不知道该给谁出周报。");
        }
        return publish ? weeklyService.publish(userId, useLlm) : weeklyService.generateDryRun(userId, useLlm);
    }

    /** 最近一期记忆周报（解析后的完整内容，含整理建议与是否已应用） */
    @GetMapping("/weekly/latest")
    public Map<String, Object> weeklyLatest() {
        String userId = ownerUserId();
        Map<String, Object> latest = userId.isBlank() ? null : weeklyService.latest(userId);
        return latest == null ? Map.of("exists", false) : latest;
    }

    /** 应用最近一期周报里的整理建议（合并重复经历 + TASK 晋升 PROFILE） */
    @PostMapping("/weekly/apply")
    public Map<String, Object> weeklyApply() {
        String userId = ownerUserId();
        if (userId.isBlank()) {
            return Map.of("message", "没配归属人 openid");
        }
        return weeklyService.applyLatest(userId);
    }

    /**
     * 事实层只读体检（2026-12-15）：孤儿 subject / 同规范重复 / 过期仍 ACTIVE。
     * 深度调研的结论就来自它查出来的三类脏数据。
     */
    @GetMapping("/facts/audit")
    public Map<String, Object> factAudit() {
        return factMaintenance.audit();
    }

    /**
     * 事实层修复（默认 **dry-run**）：合并同规范化 subject、把过期事实标 EXPIRED。
     * 传 {@code apply=true} 才写库；不物理删除任何行。
     */
    @PostMapping("/facts/repair")
    public Map<String, Object> factRepair(@RequestParam(value = "apply", defaultValue = "false") boolean apply) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apply", apply);
        result.put("merge", factMaintenance.mergeDuplicateSubjects(apply));
        result.put("expireValidTo", factMaintenance.expireByValidTo(apply));
        result.put("expireTimeBound", factMaintenance.expireTimeBound(apply));
        return result;
    }

    /**
     * 画像/经历/任务三层只读体检（2026-12-15）：缺有效期的 TASK、长期没动的 TASK、
     * 过期未清理、EXPERIENCE 近似重复组。
     */
    @GetMapping("/layers/audit")
    public Map<String, Object> layerAudit() {
        return layerMaintenance.audit();
    }

    /**
     * 三层修复（默认 **dry-run**）：补 TASK 有效期、长期未动 TASK 标 EXPIRED、
     * EXPERIENCE 近似重复合并。传 {@code apply=true} 才写库；不物理删除。
     */
    @PostMapping("/layers/repair")
    public Map<String, Object> layerRepair(@RequestParam(value = "apply", defaultValue = "false") boolean apply,
                                           @RequestParam(value = "backfill", defaultValue = "true") boolean backfill,
                                           @RequestParam(value = "expire", defaultValue = "true") boolean expire,
                                           @RequestParam(value = "dedupe", defaultValue = "true") boolean dedupe) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apply", apply);
        if (backfill) {
            result.put("backfillTaskValidity", layerMaintenance.backfillTaskValidity(apply));
        }
        if (expire) {
            result.put("expireStaleTasks", layerMaintenance.expireStaleTasks(apply));
        }
        if (dedupe) {
            result.put("dedupeExperiences", layerMaintenance.dedupeExperiences(apply));
        }
        return result;
    }

    /**
     * 按 id 选择性过期 TASK（人工审阅过干跑清单后的清理）：ids 用逗号分隔，如 {@code ids=73,91}。
     */
    @PostMapping("/layers/expire-tasks")
    public Map<String, Object> expireTasks(@RequestParam(value = "apply", defaultValue = "false") boolean apply,
                                           @RequestParam(value = "ids", required = false) List<Long> ids) {
        return layerMaintenance.expireTasksByIds(apply, ids);
    }

    @PostMapping("/reclassify")
    public Map<String, Object> reclassify(@RequestParam(value = "apply", defaultValue = "false") boolean apply) {
        return memoryService.backfillProfileCategories(apply);
    }

    @PostMapping("/extract")
    public Map<String, Object> extractNow() {
        String userId = ownerUserId();
        if (userId.isBlank()) {
            return Map.of("accepted", false, "message", "没配「归属人 openid」，不知道该整理谁的记忆。");
        }
        boolean queued = extractionScheduler.runNow(userId);
        if (!queued) {
            return Map.of("accepted", false, "message", "没能排队：要么这个用户的记忆被关了，要么上一次提取还在跑。");
        }
        return Map.of("message", "已排队，通常 10~40 秒跑完（带思考）。结果会出现在下面的「提取记录」和「事实卡片」里。");
    }

    /** 缺向量的事实条数（用户是先有事实、后填的 api-key，所以这个数要能看见并会自己回落到 0） */
    private long missingVectors() {
        String userId = ownerUserId();
        if (userId.isBlank()) {
            return 0L;
        }
        try {
            return factService.countMissingEmbedding(userId);
        } catch (Exception e) {
            return 0L;
        }
    }

    private String source(String raw) {
        return switch (raw == null ? "" : raw) {
            case "DOC" -> "图片/文件（基线）";
            case "USER" -> "用户说的（补丁）";
            case "AUTO" -> "推断";
            default -> raw == null ? "-" : raw;
        };
    }

    private String status(String raw) {
        return switch (raw == null ? "" : raw) {
            case "ACTIVE" -> "有效";
            case "SUPERSEDED" -> "已被取代";
            case "EXPIRED" -> "已过期";
            default -> raw == null ? "-" : raw;
        };
    }

    private List<MemoryExtractionRun> bounded(int limit) {
        int size = Math.max(1, Math.min(100, limit));
        List<MemoryExtractionRun> all = runs.findTop100ByOrderByCreatedAtDesc();
        return all.size() <= size ? all : all.subList(0, size);
    }

    private int todayWrites(LocalDateTime today) {
        String userId = ownerUserId();
        if (userId.isBlank()) {
            return 0;
        }
        int count = 0;
        for (MemoryChangeLog entry : changeLogs.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, 200))) {
            if (entry.getCreatedAt() == null || entry.getCreatedAt().isBefore(today)) {
                break;
            }
            if (entry.getAfterContent() != null && !entry.getAfterContent().isBlank()) {
                count++;
            }
        }
        return count;
    }

    private String skipDetail(Map<String, Integer> reasons) {
        if (reasons.isEmpty()) {
            return "无";
        }
        StringBuilder text = new StringBuilder();
        reasons.forEach((key, value) -> text.append(text.length() == 0 ? "" : "/").append(reason(key)).append(" ").append(value));
        return text.toString();
    }

    private String reason(String raw) {
        return switch (raw) {
            case "WINDOW_EMPTY" -> "没有可读轮次";
            case "PRECHECK" -> "前置门槛（无实质内容）";
            case "TRANSACTIONAL" -> "全是事务型（问课表/设提醒这类）";
            case "PARSE_FAILED" -> "模型输出没解析出来（多半是思考把额度吃满）";
            case "STALE" -> "结果过期未写回";
            case "FAILED" -> "调用/解析失败";
            default -> raw;
        };
    }

    private String trigger(String raw) {
        return switch (raw == null ? "" : raw) {
            case "TOOL" -> "工具调用";
            case "MANUAL" -> "手动";
            default -> "自动";
        };
    }

    private String action(String raw) {
        return switch (raw == null ? "" : raw) {
            case "ADD" -> "新增";
            case "UPDATE" -> "改写";
            case "CONFIRM" -> "确认（同值，不新增）";
            case "SUPERSEDE" -> "替换（留旧行）";
            case "COMPLETE" -> "标记完成";
            case "ARCHIVE" -> "归档";
            case "ARCHIVE_CREATE" -> "生成归档";
            case "CONFIRM_REJECT" -> "确认被拒";
            default -> raw == null ? "-" : raw;
        };
    }

    private String layer(String raw) {
        return switch (raw == null ? "" : raw) {
            case "PROFILE" -> "长期设定";
            case "TASK" -> "中期事项";
            case "EXPERIENCE" -> "经历";
            // 三表合并（2026-09-18）前的历史行还在库里，旧值保留映射
            case "CORE" -> "核心";
            case "WORK" -> "中期";
            case "FACT" -> "事实";
            case "ARCHIVE" -> "归档";
            default -> raw == null ? "-" : raw;
        };
    }

    private String operator(String raw) {
        return switch (raw == null ? "" : raw) {
            case "AUTO" -> "自动提取";
            case "USER" -> "用户确认";
            case "SYSTEM" -> "系统流程";
            case "TOOL" -> "工具写入";
            default -> raw == null ? "-" : raw;
        };
    }

    private String content(MemoryChangeLog entry) {
        String before = entry.getBeforeContent();
        String after = entry.getAfterContent();
        if (after == null || after.isBlank()) {
            return before == null ? "（无正文事件）" : "（已遗忘）" + clip(before, 60);
        }
        if (before == null || before.isBlank()) {
            return clip(after, 120);
        }
        return clip(before, 60) + " → " + clip(after, 60);
    }

    private String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String single = text.replace('\n', ' ').trim();
        return single.length() <= max ? single : single.substring(0, max - 1) + "…";
    }

    private Map<String, Object> row(String label, String value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("label", label);
        row.put("value", value);
        return row;
    }

    /** 与「它自己」页签一致：面板看的都是机主自己的数据 */
    private String ownerUserId() {
        String openid = alertProperties.getQqOpenid();
        return openid == null ? "" : openid.trim();
    }
}

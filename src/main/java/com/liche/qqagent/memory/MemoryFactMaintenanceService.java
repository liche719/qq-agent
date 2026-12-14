package com.liche.qqagent.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 事实层体检与修复（2026-12-15，从一次深度调研里长出来的）。
 *
 * <p><b>为什么需要它</b>：生产库 48 条 ACTIVE 事实里，深度调研查出三类脏数据：
 * <ul>
 *   <li><b>孤儿 subject</b>：有过事实、但现在没有任何 ACTIVE 值（如 {@code 周三·Java课} 的教室）——
 *       用户问"java 课上哪"时，召回只能空手而归；</li>
 *   <li><b>同一件事多种写法</b>：{@code 周五·课} / {@code 周五课} / {@code 11周开始·周五下午·课}
 *       三个 subject 并存；实体归一只做"规范化后完全一致"，而且 10-26 才上线，老数据从未迁移；</li>
 *   <li><b>过期却仍 ACTIVE</b>：带"当前周次 / 截至 2026-10-31 / 更新到 11-01"的事实，以及一条
 *       {@code validTo} 已过期但状态还是 ACTIVE 的。</li>
 * </ul>
 *
 * <p><b>默认全部 dry-run</b>：{@code apply=false} 只报告不写库；确认过分布再 apply。
 * 修复只做两件**低风险、可解释**的事：合并同规范化 subject、把过期事实标 EXPIRED；
 * 孤儿 subject 只列清单——那些值需要用户重新说一遍，不能猜。
 */
@Service
public class MemoryFactMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MemoryFactMaintenanceService.class);

    /** subject 里带这些相对时间词的，过一阵就指向错误的时间，不能一直 ACTIVE */
    private static final Pattern RELATIVE_TIME_SUBJECT = Pattern.compile(
            "当前周次|本周|这周|下周|下下周|第[一二三四五六七八九十\\d]+周|\\d+周");

    /** object 里的"截至 2026-10-31"这类截止时间 */
    private static final Pattern AS_OF_DATE = Pattern.compile("截至\\s*(\\d{4}-\\d{2}-\\d{2})");

    /** object 就是一个日期/日期时间（如"2026-11-01 18:00"），配合"更新时间/日期/时间"谓词使用 */
    private static final Pattern DATE_AT_START = Pattern.compile("^\\s*(\\d{4}-\\d{2}-\\d{2})");

    private final MemoryFactRepository repository;

    public MemoryFactMaintenanceService(MemoryFactRepository repository) {
        this.repository = repository;
    }

    /**
     * 每天凌晨跑一次只读体检（2026-12-15 加）：让事实层漂移自己冒出来，不用等人想起去调接口。
     *
     * <p>只写日志、不改数据。发现的量会进日志；详细清单仍走 {@code GET /api/admin/memory/facts/audit}。
     * 时间放在 03:30（避开 03:00 的备份）。
     */
    @org.springframework.scheduling.annotation.Scheduled(
            cron = "${memory.fact-audit-cron:0 30 3 * * ?}")
    public void scheduledAudit() {
        try {
            Map<String, Object> report = audit();
            int duplicates = ((List<?>) report.get("duplicateSubjects")).size();
            int expired = ((List<?>) report.get("validToExpiredButActive")).size();
            int timeBound = ((List<?>) report.get("timeBoundActive")).size();
            int active = (int) report.getOrDefault("activeFacts", 0);
            if (duplicates + expired + timeBound > 0) {
                log.warn("事实层体检：active={} 同规范重复={} validTo过期={} 相对时间词={}（详见 /api/admin/memory/facts/audit）",
                        active, duplicates, expired, timeBound);
            } else {
                log.info("事实层体检：active={} 无异常", active);
            }
        } catch (RuntimeException exception) {
            // 体检失败不能影响正常聊天
            log.warn("事实层体检失败（不影响服务）：{}", exception.getMessage());
        }
    }

    /**
     * 过期判定（纯函数，便于单测）。
     *
     * @return 过期原因；null 表示没过期
     */
    static String timeBoundReason(MemoryFact fact, LocalDate today) {
        if (fact == null) {
            return null;
        }
        String subject = fact.getSubject() == null ? "" : fact.getSubject();
        String predicate = fact.getPredicate() == null ? "" : fact.getPredicate();
        String object = fact.getObject() == null ? "" : fact.getObject();
        if (RELATIVE_TIME_SUBJECT.matcher(subject).find()) {
            return "subject 带相对时间词：" + subject;
        }
        Matcher asOf = AS_OF_DATE.matcher(object);
        if (asOf.find()) {
            LocalDate date = parseDate(asOf.group(1));
            if (date != null && date.isBefore(today)) {
                return "object 里的截止时间已过：截至 " + asOf.group(1);
            }
        }
        Matcher start = DATE_AT_START.matcher(object);
        // 只对"指向未来/下一次"的谓词做过去日期判定。
        // 不能包含「开始日期」这类**历史事实**——"实习 2026-11-05 开始"过了那天依然为真，
        // 生产审计时它被误标成过剩（2026-12-15 修）。
        if (start.find() && (predicate.contains("更新") || predicate.contains("下次")
                || predicate.contains("到期") || predicate.contains("截止"))) {
            LocalDate date = parseDate(start.group(1));
            if (date != null && date.isBefore(today)) {
                return predicate + " 指向过去的日期：" + start.group(1);
            }
        }
        if (subject.contains("卡池") && predicate.contains("更新时间")) {
            return "卡池更新时间类的短期信息";
        }
        return null;
    }

    private static LocalDate parseDate(String text) {
        try {
            return LocalDate.parse(text);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /** 只读体检：孤儿 subject / 同规范重复 / validTo 过期仍 ACTIVE / 相对时间词 */
    public Map<String, Object> audit() {
        List<MemoryFact> all = repository.findAll();
        LocalDate today = LocalDate.now();
        List<MemoryFact> active = all.stream()
                .filter(fact -> MemoryFact.STATUS_ACTIVE.equals(fact.getStatus()))
                .toList();

        // 1) 孤儿 subject：有历史行、但没有 ACTIVE 行的 subject
        Set<String> activeCanon = new LinkedHashSet<>();
        for (MemoryFact fact : active) {
            activeCanon.add(MemoryEntityService.normalize(fact.getSubject()));
        }
        Map<String, List<MemoryFact>> nonActiveByCanon = new LinkedHashMap<>();
        for (MemoryFact fact : all) {
            if (MemoryFact.STATUS_ACTIVE.equals(fact.getStatus())) {
                continue;
            }
            String canon = MemoryEntityService.normalize(fact.getSubject());
            if (!activeCanon.contains(canon)) {
                nonActiveByCanon.computeIfAbsent(canon, key -> new ArrayList<>()).add(fact);
            }
        }
        List<Map<String, Object>> orphans = new ArrayList<>();
        nonActiveByCanon.forEach((canon, rows) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("subject", rows.get(0).getSubject());
            List<String> details = new ArrayList<>();
            for (MemoryFact row : rows) {
                details.add(row.getPredicate() + "=" + row.getObject() + "(" + row.getStatus() + ")");
            }
            item.put("rows", details.size());
            item.put("detail", String.join(" ; ", details));
            orphans.add(item);
        });

        // 2) 同规范化 subject 的重复（ACTIVE）
        Map<String, Set<String>> rawByCanon = new LinkedHashMap<>();
        for (MemoryFact fact : active) {
            String canon = MemoryEntityService.normalize(fact.getSubject());
            rawByCanon.computeIfAbsent(canon, key -> new LinkedHashSet<>()).add(fact.getSubject());
        }
        List<Map<String, Object>> duplicates = new ArrayList<>();
        rawByCanon.forEach((canon, names) -> {
            if (names.size() > 1) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("canonical", canon);
                item.put("variants", new ArrayList<>(names));
                duplicates.add(item);
            }
        });

        // 3) validTo 已过期但仍 ACTIVE
        List<Map<String, Object>> expiredValidity = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (MemoryFact fact : active) {
            if (fact.getValidTo() != null && fact.getValidTo().isBefore(now)) {
                expiredValidity.add(describe(fact));
            }
        }

        // 4) 相对时间词 / 截至日已过
        List<Map<String, Object>> timeBound = new ArrayList<>();
        for (MemoryFact fact : active) {
            String reason = timeBoundReason(fact, today);
            if (reason != null) {
                Map<String, Object> item = describe(fact);
                item.put("reason", reason);
                timeBound.add(item);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalRows", all.size());
        result.put("activeFacts", active.size());
        result.put("orphanSubjects", orphans);
        result.put("duplicateSubjects", duplicates);
        result.put("validToExpiredButActive", expiredValidity);
        result.put("timeBoundActive", timeBound);
        return result;
    }

    private static Map<String, Object> describe(MemoryFact fact) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", fact.getId());
        item.put("subject", fact.getSubject());
        item.put("predicate", fact.getPredicate());
        item.put("object", fact.getObject());
        return item;
    }

    /**
     * 合并「规范化后相同」的 subject（只动 ACTIVE 行）。
     *
     * <p>目标写法统一成规范化后的 subject（如 {@code 周五课}）。
     * 如果合并后同一个 predicate 出现多个 ACTIVE 值：保留 {@code updatedAt} 最新的那条，
     * 其余标 SUPERSEDED 并记录 {@code supersededBy}——**不物理删除**，和取代链保持一致。
     */
    @Transactional
    public Map<String, Object> mergeDuplicateSubjects(boolean apply) {
        List<MemoryFact> active = repository.findAll().stream()
                .filter(fact -> MemoryFact.STATUS_ACTIVE.equals(fact.getStatus()))
                .toList();
        Map<String, List<MemoryFact>> byCanon = new LinkedHashMap<>();
        for (MemoryFact fact : active) {
            byCanon.computeIfAbsent(MemoryEntityService.normalize(fact.getSubject()), key -> new ArrayList<>())
                    .add(fact);
        }
        int mergedRows = 0;
        int superseded = 0;
        List<String> groups = new ArrayList<>();
        for (Map.Entry<String, List<MemoryFact>> entry : byCanon.entrySet()) {
            String canonical = entry.getKey();
            List<MemoryFact> rows = entry.getValue();
            Set<String> distinctSubjects = new LinkedHashSet<>();
            for (MemoryFact fact : rows) {
                distinctSubjects.add(fact.getSubject());
            }
            if (distinctSubjects.size() <= 1) {
                continue;
            }
            groups.add(canonical + " <- " + distinctSubjects);
            if (!apply) {
                mergedRows += rows.size() - 1;
                continue;
            }
            LocalDateTime now = LocalDateTime.now();
            // 先按原始 updatedAt 定冲突，再改名——改名时如果刷新 updatedAt，会把旧值洗成"最新"，
            // 等于让旧值在冲突里反杀新值（2026-12-15 单测抓到的）。
            Map<String, List<MemoryFact>> byPredicate = new LinkedHashMap<>();
            for (MemoryFact fact : rows) {
                byPredicate.computeIfAbsent(
                        fact.getPredicate() == null ? "" : fact.getPredicate().toLowerCase(java.util.Locale.ROOT),
                        key -> new ArrayList<>()).add(fact);
            }
            for (List<MemoryFact> same : byPredicate.values()) {
                if (same.size() <= 1) {
                    continue;
                }
                same.sort((left, right) -> {
                    LocalDateTime l = left.getUpdatedAt() == null ? LocalDateTime.MIN : left.getUpdatedAt();
                    LocalDateTime r = right.getUpdatedAt() == null ? LocalDateTime.MIN : right.getUpdatedAt();
                    return r.compareTo(l);
                });
                MemoryFact keep = same.get(0);
                for (int i = 1; i < same.size(); i++) {
                    MemoryFact loser = same.get(i);
                    loser.setStatus(MemoryFact.STATUS_SUPERSEDED);
                    loser.setSupersededBy(keep.getId());
                    loser.setUpdatedAt(now);
                    superseded++;
                }
            }
            for (MemoryFact fact : rows) {
                if (!canonical.equals(fact.getSubject())) {
                    fact.setSubject(canonical);
                    mergedRows++;
                }
            }
            repository.saveAll(rows);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("applied", apply);
        result.put("groups", groups);
        result.put("rowsRenamed", mergedRows);
        result.put("supersededOnPredicateConflict", superseded);
        log.info("事实 subject 合并 applied={} groups={} renamed={} superseded={}",
                apply, groups.size(), mergedRows, superseded);
        return result;
    }

    /** 把 validTo 已过期但仍 ACTIVE 的事实标成 EXPIRED（不删） */
    @Transactional
    public Map<String, Object> expireByValidTo(boolean apply) {
        LocalDateTime now = LocalDateTime.now();
        List<MemoryFact> expired = repository.findAll().stream()
                .filter(fact -> MemoryFact.STATUS_ACTIVE.equals(fact.getStatus()))
                .filter(fact -> fact.getValidTo() != null && fact.getValidTo().isBefore(now))
                .toList();
        List<Long> ids = new ArrayList<>();
        for (MemoryFact fact : expired) {
            ids.add(fact.getId());
            if (apply) {
                fact.setStatus(MemoryFact.STATUS_EXPIRED);
                fact.setUpdatedAt(now);
                repository.save(fact);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("applied", apply);
        result.put("expiredIds", ids);
        return result;
    }

    /** 把"带相对时间词 / 截至日已过"的 ACTIVE 事实标成 EXPIRED（不删） */
    @Transactional
    public Map<String, Object> expireTimeBound(boolean apply) {
        LocalDate today = LocalDate.now();
        LocalDateTime now = LocalDateTime.now();
        List<MemoryFact> stale = repository.findAll().stream()
                .filter(fact -> MemoryFact.STATUS_ACTIVE.equals(fact.getStatus()))
                .filter(fact -> timeBoundReason(fact, today) != null)
                .toList();
        List<Map<String, Object>> items = new ArrayList<>();
        for (MemoryFact fact : stale) {
            Map<String, Object> item = describe(fact);
            item.put("reason", timeBoundReason(fact, today));
            items.add(item);
            if (apply) {
                fact.setStatus(MemoryFact.STATUS_EXPIRED);
                fact.setUpdatedAt(now);
                repository.save(fact);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("applied", apply);
        result.put("expired", items);
        return result;
    }
}

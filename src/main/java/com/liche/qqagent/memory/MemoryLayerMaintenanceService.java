package com.liche.qqagent.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 画像 / 经历 / 任务三层的体检与修复（2026-12-15）。
 *
 * <p><b>为什么需要它</b>：事实层治理之后回访其余三层，生产库里发现：
 * <ul>
 *   <li>66 条 ACTIVE TASK 里 62 条没有 {@code valid_until}（都是 8~10 月的老数据，新写入
 *       已按 180 天兜底）——永不过期，且不少是"今天下午 2:00 提醒上课"这种一次性事项；</li>
 *   <li>有 TASK 已经和 PROFILE 冲突（TASK 说"目标考研"，PROFILE 说"不打算考研了，准备找工作"），
 *       但老 TASK 还在按相关度被注入；</li>
 *   <li>EXPERIENCE 里存在多组近似重复（同一段"大三开学/考研"经历写了 5 条）。</li>
 * </ul>
 *
 * <p>和 {@link MemoryFactMaintenanceService} 同一纪律：<b>默认 dry-run</b>、不物理删除、
 * 改状态而不删内容，留 {@code memory_change_log}。
 */
@Service
public class MemoryLayerMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MemoryLayerMaintenanceService.class);
    private static final int MAX_LISTED = 80;
    private static final String CHANGE_LAYER = "memory";

    private final MemoryRepository repository;
    private final MemoryContentSimilarity similarity;
    private final MemoryChangeLogRepository changeLogRepository;

    /** 写 TASK 时没给有效期时的兜底（和 MemoryService 的 applyLifecycle 同一开关） */
    @Value("${memory.task-default-ttl-days:180}")
    private int taskDefaultTtlDays = 180;

    /** TASK 多久没被更新/确认就认为是"可能已过时"（体检只列出来，是否过期由 repair 决定） */
    @Value("${memory.task-stale-days:60}")
    private int taskStaleDays = 60;

    public MemoryLayerMaintenanceService(MemoryRepository repository,
                                         MemoryContentSimilarity similarity,
                                         MemoryChangeLogRepository changeLogRepository) {
        this.repository = repository;
        this.similarity = similarity;
        this.changeLogRepository = changeLogRepository;
    }

    /** 只读体检：缺有效期的 TASK、长期没动的 TASK、过期未清理、EXPERIENCE 近似重复组 */
    public Map<String, Object> audit() {
        LocalDateTime now = LocalDateTime.now();
        List<Memory> active = activeMemories();

        Map<String, Integer> activeByKind = new LinkedHashMap<>();
        for (Memory memory : active) {
            activeByKind.merge(memory.getKind() == null ? "?" : memory.getKind(), 1, Integer::sum);
        }
        long profileWithoutCategory = active.stream()
                .filter(memory -> Memory.KIND_PROFILE.equals(memory.getKind()))
                .filter(memory -> memory.getCategory() == null || memory.getCategory().isBlank())
                .count();
        List<Memory> tasksMissingValidity = active.stream()
                .filter(memory -> Memory.KIND_TASK.equals(memory.getKind()))
                .filter(memory -> memory.getValidUntil() == null)
                .toList();
        long expiredYetActive = active.stream()
                .filter(memory -> memory.getValidUntil() != null && memory.getValidUntil().isBefore(now))
                .count();
        List<Memory> staleTasks = active.stream()
                .filter(memory -> Memory.KIND_TASK.equals(memory.getKind()))
                .filter(memory -> memory.getUpdatedAt() != null
                        && memory.getUpdatedAt().isBefore(now.minusDays(Math.max(1, taskStaleDays))))
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activeByKind", activeByKind);
        result.put("profileWithoutCategory", profileWithoutCategory);
        result.put("afterValidUntil", "写 TASK 时没给有效期默认补 " + taskDefaultTtlDays + " 天；体检阈值 " + taskStaleDays + " 天没更新算 stale");
        result.put("expiredYetActive", expiredYetActive);
        result.put("taskWithoutValidUntil", briefList(tasksMissingValidity));
        result.put("staleTasks", briefList(staleTasks));
        List<Map<String, Object>> duplicates = new ArrayList<>();
        for (List<Memory> group : duplicateGroups(active, Memory.KIND_EXPERIENCE)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("keep", brief(group.get(0)));
            List<Map<String, Object>> rest = new ArrayList<>();
            for (int i = 1; i < group.size(); i++) {
                rest.add(brief(group.get(i)));
            }
            item.put("duplicates", rest);
            duplicates.add(item);
        }
        result.put("experienceDuplicateGroups", duplicates);
        return result;
    }

    /**
     * 给缺 {@code valid_until} 的 ACTIVE TASK 补默认有效期（和写入侧规则一致：从创建时间 + TTL 天）。
     * 只补有效期，不刷新 {@code updated_at}——否则"多久没更新"的判断会被自己抹掉。
     */
    @Transactional
    public Map<String, Object> backfillTaskValidity(boolean apply) {
        int ttlDays = Math.max(1, Math.min(365, taskDefaultTtlDays));
        List<Memory> targets = activeMemories().stream()
                .filter(memory -> Memory.KIND_TASK.equals(memory.getKind()))
                .filter(memory -> memory.getValidUntil() == null)
                .toList();
        LocalDateTime now = LocalDateTime.now();
        int updated = 0;
        for (Memory memory : targets) {
            if (!apply) {
                continue;
            }
            LocalDateTime base = memory.getCreatedAt() == null ? now : memory.getCreatedAt();
            memory.setValidUntil(base.plusDays(ttlDays));
            repository.save(memory);
            updated++;
        }
        Map<String, Object> result = briefResult(apply, targets);
        result.put("ttlDays", ttlDays);
        result.put("updated", updated);
        log.info("TASK 有效期补齐 applied={} targets={} updated={}", apply, targets.size(), updated);
        return result;
    }

    /** 把超过 {@code memory.task-stale-days} 天没更新的 ACTIVE TASK 标成 EXPIRED（不删） */
    @Transactional
    public Map<String, Object> expireStaleTasks(boolean apply) {
        return expireStaleTasks(apply, taskStaleDays);
    }

    /** 可传入自定义天数（管理接口/测试用） */
    @Transactional
    public Map<String, Object> expireStaleTasks(boolean apply, int staleDays) {
        int days = Math.max(1, staleDays);
        LocalDateTime now = LocalDateTime.now();
        List<Memory> targets = activeMemories().stream()
                .filter(memory -> Memory.KIND_TASK.equals(memory.getKind()))
                .filter(memory -> memory.getUpdatedAt() != null
                        && memory.getUpdatedAt().isBefore(now.minusDays(days)))
                .toList();
        int expired = 0;
        for (Memory memory : targets) {
            if (!apply) {
                continue;
            }
            memory.setStatus(MemoryStatus.EXPIRED.name());
            memory.setUpdatedAt(now);
            memory.setLastDecisionAt(now);
            repository.save(memory);
            changeLogRepository.save(new MemoryChangeLog(memory.getUserId(), "EXPIRE", CHANGE_LAYER,
                    memory.getId(), memory.getContent(), memory.getContent(),
                    "长期未更新的工作记忆（>" + days + " 天）", "AUTO"));
            expired++;
        }
        Map<String, Object> result = briefResult(apply, targets);
        result.put("staleDays", days);
        result.put("expired", expired);
        log.info("TASK 过期清理 applied={} targets={} expired={}", apply, targets.size(), expired);
        return result;
    }

    /**
     * 只按给定 id 过期 ACTIVE TASK（人工审阅后的选择性清理）。
     *
     * <p>为什么不用 {@link #expireStaleTasks} 一把梭：生产 dry-run 的 46 条里混着
     * "寒假实习/面试准备/留级线/学工办电话"这类仍然有用的条目，按时间一刀切会误伤。
     * 所以由管理员看过清单后把"确实过时"的 id 传进来。
     */
    @Transactional
    public Map<String, Object> expireTasksByIds(boolean apply, java.util.Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("applied", apply);
            empty.put("count", 0);
            empty.put("items", List.of());
            return empty;
        }
        java.util.Set<Long> wanted = new java.util.HashSet<>(ids);
        LocalDateTime now = LocalDateTime.now();
        List<Memory> targets = activeMemories().stream()
                .filter(memory -> Memory.KIND_TASK.equals(memory.getKind()))
                .filter(memory -> memory.getId() != null && wanted.contains(memory.getId()))
                .toList();
        int expired = 0;
        for (Memory memory : targets) {
            if (!apply) {
                continue;
            }
            memory.setStatus(MemoryStatus.EXPIRED.name());
            memory.setUpdatedAt(now);
            memory.setLastDecisionAt(now);
            repository.save(memory);
            changeLogRepository.save(new MemoryChangeLog(memory.getUserId(), "EXPIRE", CHANGE_LAYER,
                    memory.getId(), memory.getContent(), memory.getContent(),
                    "人工审阅后标记过期（选择性清理）", "ADMIN"));
            expired++;
        }
        Map<String, Object> result = briefResult(apply, targets);
        result.put("expired", expired);
        log.info("TASK 选择性过期 applied={} targets={} expired={}", apply, targets.size(), expired);
        return result;
    }

    /**
     * 合并 EXPERIENCE 的近似重复组：每组保留<b>最近更新的那条</b>，其余标 SUPERSEDED 并指向保留者。
     * 相似度用写入时同一套 {@link MemoryContentSimilarity}（极性相反的句子不算重复）。
     */
    @Transactional
    public Map<String, Object> dedupeExperiences(boolean apply) {
        LocalDateTime now = LocalDateTime.now();
        List<List<Memory>> groups = duplicateGroups(activeMemories(), Memory.KIND_EXPERIENCE);
        List<Map<String, Object>> items = new ArrayList<>();
        int superseded = 0;
        for (List<Memory> group : groups) {
            Memory keep = group.get(0);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("keep", brief(keep));
            List<Long> removed = new ArrayList<>();
            for (int i = 1; i < group.size(); i++) {
                Memory duplicate = group.get(i);
                removed.add(duplicate.getId());
                if (!apply) {
                    continue;
                }
                duplicate.setStatus(MemoryStatus.SUPERSEDED.name());
                duplicate.setSupersededById(keep.getId());
                duplicate.setUpdatedAt(now);
                repository.save(duplicate);
                changeLogRepository.save(new MemoryChangeLog(duplicate.getUserId(), "SUPERSEDE", CHANGE_LAYER,
                        duplicate.getId(), duplicate.getContent(), keep.getContent(),
                        "近似重复经历合并（保留 #" + keep.getId() + "）", "AUTO"));
                superseded++;
            }
            item.put("duplicates", removed);
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("applied", apply);
        result.put("groups", items);
        result.put("superseded", superseded);
        if (apply) {
            log.info("EXPERIENCE 近似重复合并 groups={} superseded={}", groups.size(), superseded);
        }
        return result;
    }

    // ---------------- 内部 ----------------

    private List<Memory> activeMemories() {
        return repository.findAll().stream()
                .filter(memory -> memory != null
                        && MemoryStatus.ACTIVE.name().equals(memory.getStatus()))
                .toList();
    }

    /**
     * 找出同 userId 下同 kind 的近似重复组。组内第一条是"保留者"（updatedAt 最新）。
     * 贪心分组：与组内第一个比对（第一条最新），命中即入组。
     */
    private List<List<Memory>> duplicateGroups(List<Memory> active, String kind) {
        Map<String, List<Memory>> byUser = new LinkedHashMap<>();
        for (Memory memory : active) {
            if (!kind.equals(memory.getKind()) || memory.getContent() == null
                    || memory.getContent().isBlank()) {
                continue;
            }
            byUser.computeIfAbsent(memory.getUserId() == null ? "" : memory.getUserId(),
                    key -> new ArrayList<>()).add(memory);
        }
        List<List<Memory>> groups = new ArrayList<>();
        for (List<Memory> items : byUser.values()) {
            items.sort((left, right) -> {
                LocalDateTime l = left.getUpdatedAt() == null ? LocalDateTime.MIN : left.getUpdatedAt();
                LocalDateTime r = right.getUpdatedAt() == null ? LocalDateTime.MIN : right.getUpdatedAt();
                return r.compareTo(l);
            });
            List<List<Memory>> userGroups = new ArrayList<>();
            for (Memory memory : items) {
                boolean placed = false;
                for (List<Memory> group : userGroups) {
                    if (similarity.isDuplicate(group.get(0).getContent(), memory.getContent())) {
                        group.add(memory);
                        placed = true;
                        break;
                    }
                }
                if (!placed) {
                    List<Memory> group = new ArrayList<>();
                    group.add(memory);
                    userGroups.add(group);
                }
            }
            for (List<Memory> group : userGroups) {
                if (group.size() > 1) {
                    groups.add(group);
                }
            }
        }
        return groups;
    }

    private static List<Map<String, Object>> briefList(List<Memory> memories) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Memory memory : memories) {
            if (rows.size() >= MAX_LISTED) {
                break;
            }
            rows.add(brief(memory));
        }
        return rows;
    }

    private static Map<String, Object> brief(Memory memory) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", memory.getId());
        row.put("content", memory.getContent() == null ? "" : truncate(memory.getContent(), 60));
        if (memory.getUpdatedAt() != null) {
            row.put("updatedAt", memory.getUpdatedAt().toLocalDate().toString());
        }
        if (memory.getValidUntil() != null) {
            row.put("validUntil", memory.getValidUntil().toLocalDate().toString());
        }
        return row;
    }

    private static Map<String, Object> briefResult(boolean apply, List<Memory> targets) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("applied", apply);
        result.put("count", targets.size());
        result.put("items", briefList(targets));
        return result;
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}

package com.liche.qqagent.agent;

import com.liche.qqagent.tool.ToolDiscovery;
import com.liche.qqagent.tool.ToolRegistry;
import com.liche.qqagent.tool.ToolSetTrimmer;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「这一轮到底下发哪些工具」的唯一实现（2026-12-11 从 {@link AgentLoop} 抽出来）。
 *
 * <p><b>为什么要抽</b>：这段逻辑原来埋在 {@code AgentLoop.trimmedSpecifications()} 里，
 * 于是**评测复刻不出来**——{@code AgentEvalService} 当时图省事，直接用
 * {@code toolRegistry.specificationsOf(null)} 拿全量工具、再配一句"你是一个中文个人助手"。
 * 结果是评测量的东西和线上跑的东西不是一回事：渐进式披露、作用域、可见性规则（设备离线、
 * 自主模块关闭）在评测里全部不生效。**用一把量不到改动效果的尺子去改提示词，等于盲改。**
 *
 * <p>顺序是有含义的，不要随便调换：
 * <ol>
 *   <li>{@link ToolRegistry#specificationsOf} —— 作用域过滤（哪些 provider 允许、哪些工具被点名禁止）；</li>
 *   <li>渐进式披露 —— 普通对话只发核心工具，长尾靠 {@code discoverTools} 解锁；</li>
 *   <li>自主模块开关 —— 关掉后连 self* 的 schema 都不给看；</li>
 *   <li>{@link ToolSetTrimmer} —— 各模块自己声明的可见性规则（如设备节点离线就不发设备工具）；</li>
 *   <li>本轮已解锁的工具并回来 —— 同一轮内解锁立即生效。</li>
 * </ol>
 */
@Component
public class ToolsetAssembler {

    private static final Logger log = LoggerFactory.getLogger(ToolsetAssembler.class);

    private final ToolRegistry toolRegistry;

    @Autowired(required = false)
    private ToolSetTrimmer toolSetTrimmer;

    @Autowired(required = false)
    private com.liche.qqagent.self.SelfSwitch selfSwitch;

    /** 渐进式工具披露（2026-10-22）：普通对话只发核心工具，缺了再 discoverTools 解锁 */
    @Value("${agent.tools.progressive:true}")
    private boolean progressiveTools = true;

    /** 自主模块关掉后，连工具都不给它看（2026-10-24） */
    private static final Set<String> SELF_PROVIDERS = Set.of(
            "AgentSelfTool", "AgentQuestTool", "AgentSeedTool", "SelfWorkspaceTool", "SelfSpeakTool");

    public ToolsetAssembler(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /**
     * @param userId 当前用户（可见性规则可能按用户区分，如"自主模块只属于机主"）
     * @param scope  本轮作用域；null 或未限定 = 普通对话
     */
    public List<ToolSpecification> assemble(String userId, TurnScope scope) {
        List<ToolSpecification> all = toolRegistry.specificationsOf(scope);
        List<ToolSpecification> visible = all;

        // 作用域调用（"它自己的时间"）不裁：那边本来就只有一小撮工具
        boolean scoped = scope != null && scope.isScoped();
        if (progressiveTools && !scoped) {
            Map<String, String> providerByName = providerIndex();
            visible = all.stream()
                    .filter(spec -> com.liche.qqagent.tool.ToolCatalog.isCore(providerByName.get(spec.name())))
                    .toList();
            log.info("渐进式工具：本轮带 {} 个 / 共 {} 个（其余用 discoverTools 解锁）",
                    visible.size(), all.size());
        }

        if (selfSwitch != null && !selfSwitch.enabled()) {
            Map<String, String> providerByName = providerIndex();
            visible = visible.stream()
                    .filter(spec -> !SELF_PROVIDERS.contains(providerByName.get(spec.name())))
                    .toList();
        }

        List<ToolSpecification> base = visible;
        Set<String> blocked = Set.of();
        if (toolSetTrimmer != null) {
            ToolSetTrimmer.TrimResult trimmed = toolSetTrimmer.trim(visible, userId);
            base = trimmed.specifications();
            blocked = trimmed.hidden() == null ? Set.of() : trimmed.hidden();
        }

        // 本轮通过 discoverTools 解锁的工具并进来（同一轮立即可用）
        return mergeUnlocked(all, base, blocked, ToolDiscovery.unlocked());
    }

    /**
     * 把本轮解锁的工具并回下发列表。
     *
     * <p><b>blocked 必须参与</b>：解锁是"按需多给"，不能变成"绕过可见性规则"。
     * 2026-12-11 实测过一次：设备节点离线时 {@code listDir} 已被规则藏起来，模型一调
     * {@code discoverTools} 就把它变回了上下文——离线节点又变成"注定超时的工具"。
     */
    static List<ToolSpecification> mergeUnlocked(List<ToolSpecification> all,
                                                 List<ToolSpecification> base,
                                                 Set<String> blocked,
                                                 Set<String> unlocked) {
        if (unlocked == null || unlocked.isEmpty()) {
            return base;
        }
        Set<String> names = new LinkedHashSet<>();
        List<ToolSpecification> merged = new ArrayList<>(base);
        for (ToolSpecification spec : base) {
            names.add(spec.name());
        }
        for (ToolSpecification spec : all) {
            if (blocked != null && blocked.contains(spec.name())) {
                continue;
            }
            if (unlocked.contains(spec.name()) && names.add(spec.name())) {
                merged.add(spec);
            }
        }
        return merged;
    }

    private Map<String, String> providerIndex() {
        Map<String, String> providerByName = new java.util.HashMap<>();
        for (ToolRegistry.ToolMeta meta : toolRegistry.allMetadata()) {
            providerByName.put(meta.name(), meta.providerClass());
        }
        return providerByName;
    }
}

package com.liche.qqagent.device;

import com.liche.qqagent.tool.ToolVisibilityRule;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「设备工具只在真有节点在线时才下发」（2026-12-11）。
 *
 * <p><b>为什么要藏，而不是让它去调然后失败</b>：工具集裁剪器的注释里记着一条教训——
 * "误裁的代价是模型说我没有这个能力，比多带几个工具严重得多"。这条反过来也成立：
 * **一个注定失败的工具有更严重的代价**——模型会调它、等到超时、再换一个方式试，
 * 用户看到的是"它卡住了"。而且这些 schema 每轮都在烧 prompt，换来的却是一个必然失败的分支。
 *
 * <p><b>藏与不藏的判据是"现在能不能用"</b>，不是"用户想不想用"：节点离线、或服务端没配
 * token（fail-closed），就整组不下发。节点上线后下一次组装工具集就会自动出现，
 * 不需要重启、也不需要任何开关。
 */
@Component
public class DeviceToolVisibilityRule implements ToolVisibilityRule {

    private static final Logger log = LoggerFactory.getLogger(DeviceToolVisibilityRule.class);

    /** 工具名 → 需要的能力（工具名来自 @Tool 方法名，改方法名要同步改这里） */
    private static final Map<String, DeviceCapability> TOOL_CAPABILITIES = Map.of(
            "listDir", DeviceCapability.LIST_DIR,
            "readTextFile", DeviceCapability.READ_TEXT_FILE);

    private final CapabilityNodeRegistry registry;
    private final DeviceProperties properties;

    public DeviceToolVisibilityRule(CapabilityNodeRegistry registry, DeviceProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "设备能力：没有在线节点时不请求设备的工具";
    }

    @Override
    public Set<String> hiddenFor(String userId, List<ToolSpecification> all) {
        if (all == null || all.isEmpty()) {
            return Set.of();
        }
        Set<String> hidden = new LinkedHashSet<>();
        if (!properties.usable()) {
            // 没配 token：整组藏掉。fail-closed 不是靠接口拒绝，是连 schema 都不给模型看。
            for (ToolSpecification spec : all) {
                if (spec != null && TOOL_CAPABILITIES.containsKey(spec.name())) {
                    hidden.add(spec.name());
                }
            }
            return hidden;
        }
        Set<DeviceCapability> online = registry.onlineCapabilities();
        for (ToolSpecification spec : all) {
            if (spec == null || spec.name() == null) {
                continue;
            }
            DeviceCapability required = TOOL_CAPABILITIES.get(spec.name());
            if (required != null && !online.contains(required)) {
                hidden.add(spec.name());
            }
        }
        if (!hidden.isEmpty()) {
            log.debug("设备工具本轮未下发（无在线节点）：{}", hidden);
        }
        return hidden;
    }
}

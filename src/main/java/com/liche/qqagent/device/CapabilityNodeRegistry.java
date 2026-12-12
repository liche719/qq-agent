package com.liche.qqagent.device;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在线设备节点的注册表（2026-12-11）。
 *
 * <p><b>心跳来自 poll 本身</b>，不额外开一个 heartbeat 接口：节点每隔几秒来要一次活，
 * 那次请求就已经证明它还活着。多一个接口就多一处"两边都以为对方活着"的可能。
 *
 * <p><b>离线判定必须有</b>：节点崩了、网断了、电脑关机了，如果不把工具从下发列表里摘掉，
 * 模型会一次次调用一个注定超时的工具，用户那边表现为"它卡住不说话"。这正是
 * {@link DeviceToolVisibilityRule} 存在的理由。
 */
@Component
public class CapabilityNodeRegistry {

    private static final Logger log = LoggerFactory.getLogger(CapabilityNodeRegistry.class);

    private final Map<String, DeviceNode> nodes = new ConcurrentHashMap<>();
    private final DeviceProperties properties;

    public CapabilityNodeRegistry(DeviceProperties properties) {
        this.properties = properties;
    }

    /**
     * 节点来 poll 时刷新一次心跳。
     *
     * @return 上线后（含重连）的节点快照
     */
    public DeviceNode touch(String nodeId, String name, String platform, Set<DeviceCapability> capabilities,
                            String remoteAddr) {
        long now = System.currentTimeMillis();
        DeviceNode node = new DeviceNode(nodeId, name == null || name.isBlank() ? nodeId : name,
                platform == null ? "" : platform, capabilities, remoteAddr, now);
        DeviceNode previous = nodes.put(nodeId, node);
        if (previous == null) {
            log.info("设备节点上线：{} name={} platform={} capabilities={} from={}",
                    nodeId, node.name(), node.platform(),
                    capabilities.stream().map(DeviceCapability::wireName).toList(), remoteAddr);
        } else if (!previous.capabilities().equals(capabilities)) {
            log.info("设备节点能力变化：{} {} -> {}", nodeId,
                    previous.capabilities().stream().map(DeviceCapability::wireName).toList(),
                    capabilities.stream().map(DeviceCapability::wireName).toList());
        }
        return node;
    }

    /** 当前还能干这件事的节点；多台同时在线时取最近活跃的那台 */
    public Optional<DeviceNode> nodeFor(DeviceCapability capability) {
        if (!properties.usable()) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        long ttl = properties.getNodeTtlSeconds() * 1000L;
        return nodes.values().stream()
                .filter(node -> node.supports(capability))
                .filter(node -> !node.expired(now, ttl))
                .max(Comparator.comparingLong(DeviceNode::lastSeenMillis));
    }

    /** 在线节点里出现过、且没过期的那几种能力（决定设备工具下不下发） */
    public Set<DeviceCapability> onlineCapabilities() {
        long now = System.currentTimeMillis();
        long ttl = properties.getNodeTtlSeconds() * 1000L;
        Set<DeviceCapability> online = EnumSet.noneOf(DeviceCapability.class);
        for (DeviceNode node : nodes.values()) {
            if (!node.expired(now, ttl)) {
                online.addAll(node.capabilities());
            }
        }
        return online;
    }

    public Map<String, DeviceNode> snapshot() {
        long now = System.currentTimeMillis();
        long ttl = properties.getNodeTtlSeconds() * 1000L;
        Map<String, DeviceNode> alive = new LinkedHashMap<>();
        nodes.values().stream()
                .filter(node -> !node.expired(now, ttl))
                .sorted(Comparator.comparing(DeviceNode::nodeId))
                .forEach(node -> alive.put(node.nodeId(), node));
        return alive;
    }

    /** 每 10 秒扫一次：过期节点摘掉，并留一条日志（"它什么时候掉的"比"它掉了"更有用） */
    @Scheduled(fixedDelay = 10_000L, initialDelay = 10_000L)
    public void sweep() {
        long now = System.currentTimeMillis();
        long ttl = properties.getNodeTtlSeconds() * 1000L;
        nodes.entrySet().removeIf(entry -> {
            if (entry.getValue().expired(now, ttl)) {
                log.warn("设备节点离线：{} name={} 最后心跳距今 {}s", entry.getKey(),
                        entry.getValue().name(), (now - entry.getValue().lastSeenMillis()) / 1000);
                return true;
            }
            return false;
        });
    }
}

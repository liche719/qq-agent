package com.liche.qqagent.device;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 设备节点的对接口（2026-12-11）。
 *
 * <p>三个端点，全部走 {@link DeviceAuthFilter}：
 * <ul>
 *   <li>{@code POST /api/device/poll}：节点来要活，挂起最多 {@code poll-hold-seconds} 秒；
 *       一次 poll 同时承担"心跳"职责——它能来要活，就说明它活着。</li>
 *   <li>{@code POST /api/device/result}：节点回传执行结果。</li>
 *   <li>{@code GET  /api/device/status}：排障用，看谁在线、有几笔调用在等。</li>
 * </ul>
 *
 * <p><b>挂起会不会把线程用光</b>：每个节点同一时刻只有一条 poll 连接，机器数是个位数，
 * 所以最多占用个位数个 Tomcat 线程，25 秒后自然释放。相比之下，为它引一套异步/WebSocket
 * 体系带来的复杂度不划算——这是刻意的简单。
 */
@RestController
@RequestMapping("/api/device")
public class DeviceController {

    private static final Logger log = LoggerFactory.getLogger(DeviceController.class);

    private final CapabilityNodeRegistry registry;
    private final DeviceInvocationBroker broker;
    private final DeviceProperties properties;

    public DeviceController(CapabilityNodeRegistry registry, DeviceInvocationBroker broker,
                            DeviceProperties properties) {
        this.registry = registry;
        this.broker = broker;
        this.properties = properties;
    }

    @PostMapping("/poll")
    public ResponseEntity<Map<String, Object>> poll(@RequestBody(required = false) Map<String, Object> body,
                                                    HttpServletRequest request) {
        String nodeId = text(body, "nodeId");
        if (nodeId == null || nodeId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "缺少 nodeId"));
        }
        Set<DeviceCapability> capabilities = parseCapabilities(body == null ? null : body.get("capabilities"));
        registry.touch(nodeId, text(body, "name"), text(body, "platform"), capabilities,
                request.getRemoteAddr());

        long holdMillis = properties.getPollHoldSeconds() * 1000L;
        Optional<DeviceInvocationBroker.Task> task = broker.poll(nodeId, holdMillis);
        if (task.isEmpty()) {
            // 204 = "这轮没活"，不是错误。节点据此立刻再发一次 poll。
            return ResponseEntity.noContent().build();
        }
        DeviceInvocationBroker.Task picked = task.get();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", picked.requestId());
        payload.put("capability", picked.capability().wireName());
        payload.put("arguments", picked.arguments());
        payload.put("deadlineMillis", picked.deadlineMillis());
        log.info("设备节点取走任务：{} node={} cap={}", picked.requestId(), nodeId, picked.capability().wireName());
        return ResponseEntity.ok(payload);
    }

    @PostMapping("/result")
    public ResponseEntity<Map<String, Object>> result(@RequestBody(required = false) Map<String, Object> body) {
        String requestId = text(body, "requestId");
        if (requestId == null || requestId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "缺少 requestId"));
        }
        boolean ok = Boolean.TRUE.equals(body.get("ok"));
        String content = text(body, "content");
        String error = text(body, "error");
        boolean accepted = broker.complete(requestId,
                ok ? DeviceInvocationBroker.Result.ok(content) : DeviceInvocationBroker.Result.failed(error));
        return ResponseEntity.ok(Map.of("accepted", accepted));
    }

    /** 排障用：谁在线、能力是什么、几笔调用在等 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        registry.snapshot().forEach((nodeId, node) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodeId", nodeId);
            item.put("name", node.name());
            item.put("platform", node.platform());
            item.put("capabilities", node.capabilities().stream().map(DeviceCapability::wireName).toList());
            item.put("lastSeenSecondsAgo", (System.currentTimeMillis() - node.lastSeenMillis()) / 1000);
            item.put("remoteAddr", node.remoteAddr());
            nodes.add(item);
        });
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", properties.usable());
        payload.put("nodes", nodes);
        payload.put("pendingInvocations", broker.pendingCount());
        payload.put("onlineCapabilities", registry.onlineCapabilities().stream()
                .map(DeviceCapability::wireName).toList());
        return payload;
    }

    private static String text(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** 节点声明的能力按**服务端白名单**过滤：不认识的名字直接丢掉，不让它扩展自己的权力 */
    @SuppressWarnings("unchecked")
    private static Set<DeviceCapability> parseCapabilities(Object raw) {
        Set<DeviceCapability> parsed = java.util.EnumSet.noneOf(DeviceCapability.class);
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                DeviceCapability.of(String.valueOf(item)).ifPresent(parsed::add);
            }
        } else if (raw instanceof String joined) {
            for (String item : joined.split(",")) {
                DeviceCapability.of(item).ifPresent(parsed::add);
            }
        }
        return parsed;
    }
}

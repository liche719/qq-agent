package com.liche.qqagent.device;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 服务端 ↔ 设备节点的调用中转（2026-12-11）。
 *
 * <p><b>为什么是长轮询而不是 WebSocket</b>：节点个数是个位数，一条挂 25 秒的 HTTP 连接
 * 就够用了；换成 WebSocket 要引 spring-boot-starter-websocket、要在 nginx 上加 Upgrade 头、
 * 要自己写重连与心跳——三件事都会引入新的失败模式，而收益只是省掉一次"每次调用多等几毫秒"。
 * 等他真的需要"服务器主动推给节点"时再换，现在换是过度设计。
 *
 * <p><b>为什么不共用管理后台的口令</b>：节点跑在他的电脑上，那台机器的安全性远低于服务器。
 * 设备口令泄漏只该影响"设备能力"这一层，不该顺带交出管理后台。
 *
 * <p><b>超时的语义</b>：任务在派发前超时 = 什么都没发生，可以安全重试；派发后超时 =
 * 节点可能已经干了，只读能力仍可重试，改变状态的能力必须记"结果未知"（见
 * {@link DeviceCapability#mutating()}）。这里只负责把超时如实报出去，怎么记账由工具层决定。
 */
@Component
public class DeviceInvocationBroker {

    private static final Logger log = LoggerFactory.getLogger(DeviceInvocationBroker.class);

    /** 派给某个节点的任务 */
    public record Task(String requestId, String nodeId, DeviceCapability capability,
                       Map<String, String> arguments, long deadlineMillis) {
    }

    /** 节点回传的执行结果 */
    public record Result(boolean ok, String content, String error) {
        public static Result ok(String content) {
            return new Result(true, content == null ? "" : content, "");
        }

        public static Result failed(String error) {
            return new Result(false, "", error == null ? "设备执行失败" : error);
        }
    }

    /** 没有可用节点时抛出——调用方据此决定是"告诉用户没设备"还是"当成故障" */
    public static class DeviceUnavailableException extends RuntimeException {
        public DeviceUnavailableException(String message) {
            super(message);
        }
    }

    private record Pending(Task task, CompletableFuture<Result> future) {
    }

    private final CapabilityNodeRegistry registry;
    private final DeviceProperties properties;
    /** requestId -> 等待中的调用 */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** nodeId -> 待取任务队列（每台机器一条，单进程串行取） */
    private final Map<String, BlockingQueue<Task>> queues = new ConcurrentHashMap<>();

    public DeviceInvocationBroker(CapabilityNodeRegistry registry, DeviceProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    /**
     * 发起一次设备调用。
     *
     * @throws DeviceUnavailableException 没有在线且支持该能力的节点
     */
    public CompletableFuture<Result> dispatch(DeviceCapability capability, Map<String, String> arguments) {
        DeviceNode node = registry.nodeFor(capability)
                .orElseThrow(() -> new DeviceUnavailableException(
                        "现在没有在线的设备节点能执行 " + capability.wireName()));
        String requestId = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + properties.getInvokeTimeoutSeconds() * 1000L;
        Task task = new Task(requestId, node.nodeId(), capability, arguments == null ? Map.of() : arguments, deadline);
        CompletableFuture<Result> future = new CompletableFuture<>();
        pending.put(requestId, new Pending(task, future));
        queues.computeIfAbsent(node.nodeId(), id -> new LinkedBlockingQueue<>()).offer(task);
        log.info("设备调用派发：{} node={} cap={} args={}", requestId, node.nodeId(), capability.wireName(),
                task.arguments());
        return future;
    }

    /**
     * 节点来取任务（阻塞到有活、或挂满 {@code holdMillis}）。
     *
     * <p>取之前会丢掉已经过期还没来得及派发的任务——节点重启后如果把它捞起来执行，
     * 就等于"服务端早就放弃的结果突然回来"，那比直接超时更难查。
     */
    public Optional<Task> poll(String nodeId, long holdMillis) {
        BlockingQueue<Task> queue = queues.computeIfAbsent(nodeId, id -> new LinkedBlockingQueue<>());
        long deadline = System.currentTimeMillis() + holdMillis;
        while (true) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                return Optional.empty();
            }
            Task task;
            try {
                task = queue.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            if (task == null) {
                return Optional.empty();
            }
            if (System.currentTimeMillis() > task.deadlineMillis()) {
                Pending stale = pending.remove(task.requestId());
                if (stale != null) {
                    stale.future().completeExceptionally(new TimeoutException("任务在派发前就已超时"));
                }
                log.warn("丢弃过期任务：{} node={} cap={}", task.requestId(), nodeId, task.capability().wireName());
                continue;
            }
            return Optional.of(task);
        }
    }

    /** 节点执行完回传结果 */
    public boolean complete(String requestId, Result result) {
        Pending waiting = requestId == null ? null : pending.remove(requestId);
        if (waiting == null) {
            // 任务早已超时（或重复回调）：丢弃，但要说一声，否则"结果回来了却没人接"会像丢消息
            log.warn("设备结果无人等待（可能已超时）：requestId={} ok={}", requestId, result != null && result.ok());
            return false;
        }
        waiting.future().complete(result);
        return true;
    }

    /** 每 5 秒清理过期等待：到点没回话的调用必须有个结论，不能永远挂着 */
    @Scheduled(fixedDelay = 5_000L, initialDelay = 5_000L)
    public void sweepExpired() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(entry -> {
            if (entry.getValue().task().deadlineMillis() + 5_000L < now) {
                entry.getValue().future().completeExceptionally(new TimeoutException("设备节点超时未回结果"));
                log.warn("设备调用超时：requestId={} node={} cap={}", entry.getKey(),
                        entry.getValue().task().nodeId(), entry.getValue().task().capability().wireName());
                return true;
            }
            return false;
        });
    }

    /** 面板/排障用：当前有多少次调用在等结果 */
    public int pendingCount() {
        return pending.size();
    }
}

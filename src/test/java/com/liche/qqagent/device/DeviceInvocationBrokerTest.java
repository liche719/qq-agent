package com.liche.qqagent.device;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设备调用中转的单元测试（2026-12-11）。
 *
 * <p>这几条测的是"没有节点 / 有节点 / 结果回来"三种基本形态——真正的端到端要起节点进程，
 * 那属于手工验证，不该塞进 CI（CI 里没有一台真实电脑）。
 */
class DeviceInvocationBrokerTest {

    private static DeviceProperties properties() {
        DeviceProperties properties = new DeviceProperties();
        properties.setToken("test-token");
        return properties;
    }

    private static DeviceInvocationBroker brokerWithNode(DeviceProperties properties,
                                                         CapabilityNodeRegistry registry) {
        registry.touch("node-1", "台式机", "windows/amd64", Set.of(DeviceCapability.LIST_DIR), "127.0.0.1");
        return new DeviceInvocationBroker(registry, properties);
    }

    @Test
    void dispatchWithoutOnlineNodeFailsFast() {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        DeviceInvocationBroker.DeviceUnavailableException failure = assertThrows(
                DeviceInvocationBroker.DeviceUnavailableException.class,
                () -> broker.dispatch(DeviceCapability.LIST_DIR, Map.of("path", "C:\\")));
        assertTrue(failure.getMessage().contains("list_dir"));
    }

    @Test
    void nodeWithoutTheCapabilityIsNotSelected() {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        registry.touch("node-1", "台式机", "windows/amd64", Set.of(DeviceCapability.LIST_DIR), "127.0.0.1");
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        // 节点只声明了 list_dir，问 read_text_file 应该当作"没有节点"
        assertThrows(DeviceInvocationBroker.DeviceUnavailableException.class,
                () -> broker.dispatch(DeviceCapability.READ_TEXT_FILE, Map.of("path", "C:\\a.txt")));
    }

    @Test
    void taskTravelsFromDispatchToPollToResult() throws Exception {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = brokerWithNode(properties, registry);

        CompletableFuture<DeviceInvocationBroker.Result> future =
                broker.dispatch(DeviceCapability.LIST_DIR, Map.of("path", "C:\\Users"));
        assertEquals(1, broker.pendingCount());

        DeviceInvocationBroker.Task task = broker.poll("node-1", 1_000).orElseThrow();
        assertEquals(DeviceCapability.LIST_DIR, task.capability());
        assertEquals("C:\\Users", task.arguments().get("path"));

        assertTrue(broker.complete(task.requestId(), DeviceInvocationBroker.Result.ok("[文件] a.txt  1 KB")));
        assertEquals("[文件] a.txt  1 KB", future.get(1, TimeUnit.SECONDS).content());
        assertEquals(0, broker.pendingCount());
    }

    @Test
    void pollReturnsEmptyWhenNothingIsPending() {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = brokerWithNode(properties, registry);

        assertTrue(broker.poll("node-1", 100).isEmpty());
    }

    @Test
    void resultForUnknownRequestIsRejectedInsteadOfSilentlySwallowed() {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        assertFalse(broker.complete("不存在的 requestId", DeviceInvocationBroker.Result.ok("x")));
    }

    @Test
    void deviceToolsAreHiddenWithoutOnlineNodeAndShownWithOne() {
        DeviceProperties properties = properties();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceToolVisibilityRule rule = new DeviceToolVisibilityRule(registry, properties);

        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("listDir").description("列目录").build(),
                ToolSpecification.builder().name("readTextFile").description("读文件").build(),
                ToolSpecification.builder().name("searchWeb").description("联网").build());

        assertEquals(Set.of("listDir", "readTextFile"), rule.hiddenFor("u1", specs));

        registry.touch("node-1", "台式机", "windows/amd64",
                Set.of(DeviceCapability.LIST_DIR, DeviceCapability.READ_TEXT_FILE), "127.0.0.1");
        assertEquals(Set.of(), rule.hiddenFor("u1", specs));
    }

    @Test
    void withoutTokenEverythingIsHiddenEvenIfANodeIsOnline() {
        DeviceProperties properties = new DeviceProperties(); // 没配 token
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        registry.touch("node-1", "台式机", "windows", Set.of(DeviceCapability.LIST_DIR), "127.0.0.1");
        DeviceToolVisibilityRule rule = new DeviceToolVisibilityRule(registry, properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("listDir").description("列目录").build());
        assertEquals(Set.of("listDir"), rule.hiddenFor("u1", specs));
        assertThrows(DeviceInvocationBroker.DeviceUnavailableException.class,
                () -> broker.dispatch(DeviceCapability.LIST_DIR, Map.of("path", "C:\\")));
    }
}

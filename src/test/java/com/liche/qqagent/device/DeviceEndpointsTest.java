package com.liche.qqagent.device;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备端点的 HTTP 形状与鉴权语义（2026-12-11）。
 *
 * <p>用 standaloneSetup 而不是 {@code @WebMvcTest}：这里要验证的是"我这两个类的契约"
 * （JSON 字段名、状态码、fail-closed），不需要把整条 Spring 上下文和数据库拉起来。
 */
class DeviceEndpointsTest {

    private static final String TOKEN = "device-token-for-test";

    private static DeviceProperties propertiesWithToken() {
        DeviceProperties properties = new DeviceProperties();
        properties.setToken(TOKEN);
        return properties;
    }

    private static MockMvc mvc(DeviceProperties properties, DeviceController controller) {
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new DeviceAuthFilter(properties))
                .build();
    }

    private static DeviceController controller(DeviceProperties properties, CapabilityNodeRegistry registry,
                                               DeviceInvocationBroker broker) {
        return new DeviceController(registry, broker, properties);
    }

    @Test
    void requestWithoutTokenIsRejected() throws Exception {
        DeviceProperties properties = propertiesWithToken();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        mvc(properties, controller(properties, registry, broker))
                .perform(post("/api/device/poll").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\":\"n1\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void missingTokenConfigMakesTheWholeFeatureUnavailable() throws Exception {
        DeviceProperties properties = new DeviceProperties(); // 没配 token
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        // 即便客户端"猜对"了空口令也不放行：没配就是关着
        mvc(properties, controller(properties, registry, broker))
                .perform(post("/api/device/poll").header("X-Agent-Device-Token", "")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":\"n1\"}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void idlePollReturnsNoContent() throws Exception {
        DeviceProperties properties = propertiesWithToken();
        // 长轮询默认挂 25 秒；测试里压到最小，否则这个用例自己就要跑半分钟
        properties.setPollHoldSeconds(5);
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);

        mvc(properties, controller(properties, registry, broker))
                .perform(post("/api/device/poll").header("X-Agent-Device-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\":\"n1\",\"name\":\"台式机\",\"platform\":\"windows\","
                                + "\"capabilities\":[\"list_dir\",\"read_text_file\"]}"))
                .andExpect(status().isNoContent());
    }

    @Test
    void pollDeliversAPendingTaskWithItsArguments() throws Exception {
        DeviceProperties properties = propertiesWithToken();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);
        registry.touch("n1", "台式机", "windows", Set.of(DeviceCapability.LIST_DIR), "127.0.0.1");
        broker.dispatch(DeviceCapability.LIST_DIR, Map.of("path", "C:\\Users\\33721\\Desktop"));

        mvc(properties, controller(properties, registry, broker))
                .perform(post("/api/device/poll").header("X-Agent-Device-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodeId\":\"n1\",\"capabilities\":[\"list_dir\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capability").value("list_dir"))
                .andExpect(jsonPath("$.arguments.path").value("C:\\Users\\33721\\Desktop"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    void statusListsOnlineNodes() throws Exception {
        DeviceProperties properties = propertiesWithToken();
        CapabilityNodeRegistry registry = new CapabilityNodeRegistry(properties);
        DeviceInvocationBroker broker = new DeviceInvocationBroker(registry, properties);
        registry.touch("n1", "台式机", "windows/amd64", Set.of(DeviceCapability.READ_TEXT_FILE), "10.0.0.2");

        MvcResult result = mvc(properties, controller(properties, registry, broker))
                .perform(get("/api/device/status").header("X-Agent-Device-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.nodes[0].nodeId").value("n1"))
                .andExpect(jsonPath("$.onlineCapabilities[0]").value("read_text_file"))
                .andReturn();
        org.junit.jupiter.api.Assertions.assertTrue(result.getResponse().getContentAsString()
                .contains("\"pendingInvocations\""));
    }
}

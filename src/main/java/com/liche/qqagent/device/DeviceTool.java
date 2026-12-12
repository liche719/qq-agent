package com.liche.qqagent.device;

import com.liche.qqagent.tool.AgentToolProvider;
import com.liche.qqagent.tool.ToolBusinessResult;
import com.liche.qqagent.tool.ToolExecutionClass;
import com.liche.qqagent.tool.ToolExecutionPolicy;
import com.liche.qqagent.tool.ToolRiskLevel;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 「在机主自己的电脑上做事」的那组工具（2026-12-11）。
 *
 * <p><b>为什么它不是一个通道</b>：通道解决"人和 Agent 怎么找到对方"，QQ 已经够了——
 * 手机和电脑上都有 QQ。这里补的是另外两样：**眼**（看得见他机器上的文件）和**手**
 * （在机器上执行动作）。所以它是一组工具，不是一个 channel。
 *
 * <p><b>为什么第一版只有只读</b>：读文件失败重试是安全的，写文件和执行命令不是。
 * 先把"节点在线 → 能力可见 → 模型调用 → 结果回传 → trace 落库"这条通路证明通，
 * 再接危险动作——**顺序反了的话，第一次接命令执行就会在没有任何审计的情况下跑起来**。
 *
 * <p><b>节点离线时这些工具根本不下发</b>（见 {@link DeviceToolVisibilityRule}）：
 * 一个注定超时的工具留在列表里，模型会一次次去调，用户看到的是"它卡住不说话"。
 */
@Component
public class DeviceTool implements AgentToolProvider {

    private static final Logger log = LoggerFactory.getLogger(DeviceTool.class);

    private final DeviceInvocationBroker broker;
    private final DeviceProperties properties;

    public DeviceTool(DeviceInvocationBroker broker, DeviceProperties properties) {
        this.broker = broker;
        this.properties = properties;
    }

    @Tool(value = "查看机主自己电脑上某个目录里有哪些文件。返回名称、类型、大小和修改时间。"
            + "只有机主的机器在线时才可用；问的是服务器或云端的文件时不要用这个。")
    @ToolExecutionPolicy(value = ToolExecutionClass.SLOW_EXTERNAL, retryable = true,
            hasSideEffect = false, riskLevel = ToolRiskLevel.LOW)
    public ToolBusinessResult listDir(@P("目录的绝对路径，如 C:\\Users\\33721\\Desktop") String path) {
        if (path == null || path.isBlank()) {
            return ToolBusinessResult.needsInput("要列哪个目录？给我一个绝对路径。");
        }
        Map<String, String> args = new LinkedHashMap<>();
        args.put("path", path.trim());
        args.put("maxEntries", String.valueOf(properties.getMaxListEntries()));
        return invoke(DeviceCapability.LIST_DIR, args, "目录 " + path);
    }

    @Tool(value = "读取机主自己电脑上某个文本文件的内容（源码、笔记、配置、日志等）。"
            + "只读文本，二进制文件或超大文件会被截断；只有机主的机器在线时才可用。")
    @ToolExecutionPolicy(value = ToolExecutionClass.SLOW_EXTERNAL, retryable = true,
            hasSideEffect = false, riskLevel = ToolRiskLevel.LOW)
    public ToolBusinessResult readTextFile(
            @P("文件的绝对路径") String path,
            @P("最多读取多少字节，不填用默认值（64KB）") Integer maxBytes) {
        if (path == null || path.isBlank()) {
            return ToolBusinessResult.needsInput("要读哪个文件？给我一个绝对路径。");
        }
        int limit = maxBytes == null || maxBytes <= 0
                ? properties.getMaxReadBytes()
                : Math.min(maxBytes, properties.getMaxReadBytes());
        Map<String, String> args = new LinkedHashMap<>();
        args.put("path", path.trim());
        args.put("maxBytes", String.valueOf(limit));
        return invoke(DeviceCapability.READ_TEXT_FILE, args, "文件 " + path);
    }

    private ToolBusinessResult invoke(DeviceCapability capability, Map<String, String> args, String subject) {
        long waitSeconds = properties.getInvokeTimeoutSeconds() + 5L;
        try {
            DeviceInvocationBroker.Result result = broker.dispatch(capability, args)
                    .get(waitSeconds, TimeUnit.SECONDS);
            if (result.ok()) {
                return ToolBusinessResult.success(result.content());
            }
            return ToolBusinessResult.failure("读取" + subject + "失败：" + result.error());
        } catch (DeviceInvocationBroker.DeviceUnavailableException unavailable) {
            return ToolBusinessResult.failure("现在没有在线的设备节点，读不到机主电脑上的" + subject
                    + "。可以告诉用户先把设备节点启动起来，或者改用别的方式。");
        } catch (TimeoutException timeout) {
            // 只读能力超时 = 没读到，重试是安全的；改变状态的能力超时必须记"结果未知"，
            // 否则一次网络抖动就会让模型重做同一个写操作（这条规则见 DeviceCapability.mutating()）
            if (capability.mutating()) {
                return ToolBusinessResult.unknown("设备节点没有在时限内回话，读取" + subject
                        + "的结果未知，先不要重复执行。");
            }
            return ToolBusinessResult.retryableFailure("设备节点没有在时限内回话，可以再试一次。");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolBusinessResult.failure("这次设备调用被中断了。");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof TimeoutException) {
                return ToolBusinessResult.retryableFailure("设备节点没有在时限内回话，可以再试一次。");
            }
            log.warn("设备调用失败：{} {}", subject, cause.toString());
            return ToolBusinessResult.failure("设备调用失败：" + cause.getMessage());
        }
    }
}

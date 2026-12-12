package com.liche.qqagent.device;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 设备能力节点（2026-12-11）：让 Agent 能在机主自己的电脑上执行受限动作。
 *
 * <p><b>为什么不是"再接一个聊天通道"</b>：通道解决的是"人找 Agent / Agent 找人"，QQ 已经够了
 * （手机、电脑都有 QQ）。缺的是另外两样——**眼**（看见你环境里的文件、状态）和**手**（在机器上做事）。
 * 所以节点不是 channel 的实现，而是一个"工具提供方"：它在启动时向服务器声明自己能干哪些活。
 *
 * <p><b>fail-closed</b>：{@code token} 为空时整套设备功能不生效——工具不下发、接口一律拒绝。
 * 一个能远程读文件、将来还能执行命令的入口，**默认必须是关的**，不能靠"记得把它关掉"。
 */
@ConfigurationProperties(prefix = "agent.device")
public class DeviceProperties {

    /** 总开关；false 时即使配了 token 也不启用（灰度/排障用） */
    private boolean enabled = true;

    /**
     * 节点鉴权口令，与面板的 {@code X-Agent-Admin-Key} **故意分开**：
     * 节点跑在机主自己的电脑上，一旦那台机器被拿下，泄漏的也只该是"设备能力"这一层，
     * 不能顺带把管理后台的钥匙交出去。
     */
    private String token = "";

    /**
     * 长轮询挂起时长（秒）。节点个数是个位数，挂住一条 HTTP 连接比维持 WebSocket 便宜得多，
     * 而且不需要 spring-websocket 依赖、不需要在 nginx 上折腾 Upgrade 头。
     * 25 秒小于绝大多数反代的 30/60 秒空闲超时。
     */
    private int pollHoldSeconds = 25;

    /** 一次设备调用的总时限（秒）；到点按"结果未知"或"可重试失败"处理，见 {@link DeviceCapability#mutating()} */
    private int invokeTimeoutSeconds = 20;

    /** 节点心跳容忍窗口（秒）：超过这个时间没来 poll 就视为离线，对应工具从下发列表里消失 */
    private int nodeTtlSeconds = 60;

    /** 一次读取的字节上限（服务端再截一道，节点侧也有自己的上限） */
    private int maxReadBytes = 65536;

    /** 一次列目录返回的最大条目数，防止把整个 node_modules 塞进上下文 */
    private int maxListEntries = 200;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token == null ? "" : token.trim();
    }

    public int getPollHoldSeconds() {
        return pollHoldSeconds;
    }

    public void setPollHoldSeconds(int pollHoldSeconds) {
        this.pollHoldSeconds = Math.max(5, Math.min(120, pollHoldSeconds));
    }

    public int getInvokeTimeoutSeconds() {
        return invokeTimeoutSeconds;
    }

    public void setInvokeTimeoutSeconds(int invokeTimeoutSeconds) {
        this.invokeTimeoutSeconds = Math.max(1, Math.min(600, invokeTimeoutSeconds));
    }

    public int getNodeTtlSeconds() {
        return nodeTtlSeconds;
    }

    public void setNodeTtlSeconds(int nodeTtlSeconds) {
        this.nodeTtlSeconds = Math.max(15, Math.min(3600, nodeTtlSeconds));
    }

    public int getMaxReadBytes() {
        return maxReadBytes;
    }

    public void setMaxReadBytes(int maxReadBytes) {
        this.maxReadBytes = Math.max(1024, maxReadBytes);
    }

    public int getMaxListEntries() {
        return maxListEntries;
    }

    public void setMaxListEntries(int maxListEntries) {
        this.maxListEntries = Math.max(10, maxListEntries);
    }

    /** 有 token 且开关打开才真正可用；空 token 一律视为关闭（fail-closed） */
    public boolean usable() {
        return enabled && !token.isBlank();
    }
}

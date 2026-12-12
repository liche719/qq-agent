package com.liche.qqagent.device;

import java.util.Set;

/**
 * 一个在线的设备节点（机主自己电脑上跑的那个小进程）。
 *
 * @param nodeId       节点自报的稳定 id（一台机器一个，重连不变）
 * @param name         人看的名字（"台式机"/"笔记本"），进日志和面板
 * @param platform     os 描述（windows/macos/linux），只用于展示与排查
 * @param capabilities 它声明支持的能力（已按服务端白名单过滤过，不认识的名字直接丢掉）
 * @param remoteAddr   最近一次 poll 的来源地址，出问题时能看出是哪台机器
 * @param lastSeenMillis 最近一次心跳（poll）的时间戳
 */
public record DeviceNode(String nodeId, String name, String platform, Set<DeviceCapability> capabilities,
                         String remoteAddr, long lastSeenMillis) {

    public boolean supports(DeviceCapability capability) {
        return capabilities != null && capabilities.contains(capability);
    }

    public boolean expired(long nowMillis, long ttlMillis) {
        return nowMillis - lastSeenMillis > ttlMillis;
    }
}

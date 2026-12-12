package com.liche.qqagent.device;

import java.util.Locale;
import java.util.Optional;

/**
 * 设备节点能提供的能力（白名单）。
 *
 * <p><b>为什么能力表写在服务端，而不是让节点自己报</b>：节点是他自己电脑上跑的进程，
 * 但它不应该有"把自己声明的能力说成只读"的权力——语义（尤其是 {@link #mutating()}）必须由
 * 服务端定义。节点只能声明"我支持 list_dir 这个名字"，能不能干、是不是危险，是这边说了算。
 *
 * <p>第一版只放只读能力：{@code list_dir} / {@code read_text_file}。写文件与执行命令
 * 等"手"的部分要等二次确认和审计链路跑顺了再加——**先证明通路，再开放危险动作**。
 */
public enum DeviceCapability {

    /** 列目录（只读，可安全重试） */
    LIST_DIR("list_dir", false),

    /** 读文本文件（只读，可安全重试） */
    READ_TEXT_FILE("read_text_file", false);

    private final String wireName;
    private final boolean mutating;

    DeviceCapability(String wireName, boolean mutating) {
        this.wireName = wireName;
        this.mutating = mutating;
    }

    /** 节点协议里的名字（下划线风格，避免和 Java 常量名绑定） */
    public String wireName() {
        return wireName;
    }

    /**
     * 是否改变机器状态。
     *
     * <p>这个标志决定**超时怎么记账**：只读能力超时只是"没读到"，重试安全，记可重试失败；
     * 改变状态的能力超时意味着"可能已经做了"，必须记结果未知——否则一次网络抖动就会让模型
     * 重做同一个写操作。这条规则来自工具层已有的教训，不是这里新发明的。
     */
    public boolean mutating() {
        return mutating;
    }

    public static Optional<DeviceCapability> of(String wireName) {
        if (wireName == null) {
            return Optional.empty();
        }
        String normalized = wireName.trim().toLowerCase(Locale.ROOT);
        for (DeviceCapability capability : values()) {
            if (capability.wireName.equals(normalized)) {
                return Optional.of(capability);
            }
        }
        return Optional.empty();
    }
}

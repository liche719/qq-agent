package com.liche.qqagent.channel.qq;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-16：WS 重连风暴（17:04 实测 8 秒连了 3 次 + 一次 gateway 解析失败）。
 *
 * <p>只有"当前 socket 关闭/失败"且"没有连接正在进行"才该再排一次重连；旧 socket 的迟到回调、
 * 或重连进行中的回调都必须忽略，否则旧连接一关就排队再连一次 → 互相 reset by resume → 再重连。
 */
class QqReconnectPolicyTest {

    @Test
    void currentIdleSocketShouldReconnect() {
        assertTrue(QqChannel.shouldReconnectFromSocket(true, false));
    }

    @Test
    void staleSocketCallbackShouldNotReconnect() {
        assertFalse(QqChannel.shouldReconnectFromSocket(false, false), "被替换掉的旧 socket 关闭不能触发重连");
        assertFalse(QqChannel.shouldReconnectFromSocket(false, true));
    }

    @Test
    void callbackDuringConnectShouldNotReconnect() {
        assertFalse(QqChannel.shouldReconnectFromSocket(true, true), "新连接正在建立时，旧连接的关闭回调不能再排一次重连");
    }
}

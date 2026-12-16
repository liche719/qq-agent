package com.liche.qqagent.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 全局异常拦截器：所有系统异常统一转化为自然语言友好提示，不暴露堆栈与技术参数。
 *
 * <p>2026-12-16 修：① 错误响应显式用 JSON——原来客户端带 {@code Accept: text/html} 时（浏览器直接开 API 地址/
 * 扫描器）会挑到 text/html，Map 没有对应 converter → 处理异常时又抛 HttpMessageNotWritableException；
 * ② 客户端提前断开（Broken pipe / ClientAbortException）不是服务端错误：不再记 ERROR，也不再尝试回写响应。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, String>> handleBiz(BizException e) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", e.getMessage() == null ? "请求有误" : e.getMessage()));
    }

    /** 资源不存在（如访问已移除的页面，或未启用对应模式时访问 /api/sim/*）→ 返回 404 友好提示，不记 ERROR */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNoResource(org.springframework.web.servlet.resource.NoResourceFoundException e) {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(Map.of("message",
                "请求的资源不存在：请确认访问路径，或该功能未在当前模式下启用"));
    }

    /** 客户端主动断开（浏览器关页面/刷新/扫描器半途关闭）：没有可写的响应，也不该算服务端错误 */
    @ExceptionHandler(org.apache.catalina.connector.ClientAbortException.class)
    public void handleClientAbort(org.apache.catalina.connector.ClientAbortException e) {
        log.debug("客户端提前断开连接（忽略）：{}", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleOther(Exception e) {
        if (isClientDisconnect(e)) {
            log.debug("客户端提前断开连接（忽略）：{}", e.getMessage());
            return ResponseEntity.status(499).contentType(MediaType.APPLICATION_JSON).build();
        }
        log.error("未捕获异常", e);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "出错了，请稍后再试。"));
    }

    /** 断连可能被包成 IOException / 其它异常：沿 cause 链看类型与常见消息（Broken pipe / Connection reset） */
    private static boolean isClientDisconnect(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            if (current instanceof org.apache.catalina.connector.ClientAbortException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("Broken pipe") || message.contains("Connection reset")
                    || message.contains("ClientAbort") || message.contains("Response already committed"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}

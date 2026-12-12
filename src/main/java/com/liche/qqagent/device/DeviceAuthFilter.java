package com.liche.qqagent.device;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 设备节点专用的鉴权（2026-12-11）。
 *
 * <p><b>为什么单独一个过滤器，而不复用 {@link com.liche.qqagent.config.AdminAccessFilter}</b>：
 * 两者保护的是两种完全不同的东西。面板钥匙守在服务器上；设备口令守在机主自己的电脑上，
 * 而那台机器随时可能中招。**凭据必须按"最坏情况下泄漏的是哪一块"来分**，共用口令等于把
 * 管理后台的钥匙挂在个人电脑上。
 *
 * <p><b>fail-closed</b>：没配 token 时这里直接 503，不是"跳过校验"。设备能力是一个能在
 * 他电脑上读文件、将来还能执行命令的入口，**默认必须是关的**——忘了配就是关着，不是开着。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class DeviceAuthFilter extends OncePerRequestFilter {

    static final String DEVICE_TOKEN_HEADER = "X-Agent-Device-Token";
    private static final String PREFIX = "/api/device/";

    private final DeviceProperties properties;

    public DeviceAuthFilter(DeviceProperties properties) {
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        return path == null || !path.startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!properties.usable()) {
            reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "设备能力未启用：请在服务端配置 agent.device.token");
            return;
        }
        if (!hasValidToken(request)) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "设备口令不正确");
            return;
        }
        chain.doFilter(request, response);
    }

    /** 常量时间比较：口令这种短字符串用 equals 比较会泄漏前缀长度 */
    private boolean hasValidToken(HttpServletRequest request) {
        String provided = request.getHeader(DEVICE_TOKEN_HEADER);
        if (provided == null || provided.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(properties.getToken().getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8));
    }

    private void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }
}

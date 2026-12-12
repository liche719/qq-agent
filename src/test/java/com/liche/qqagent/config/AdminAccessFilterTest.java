package com.liche.qqagent.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AdminAccessFilterTest {

    /**
     * 生产模式（require-key=true）：**密钥是唯一凭据**，回环也不例外。
     *
     * <p>这条原来把两种模式混在一个用例里断言（非白名单 IP 要 403、回环不带密钥要 401），
     * 但 403 只在"没要求密钥的本地模式"下才有意义，两种模式不可能同时成立——2026-12-12 拆开。
     */
    @Test
    void keyModeRequiresTheKeyEvenFromLoopback() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setRequireKey(true);
        properties.setAdminApiKey("expected-key");
        AdminAccessFilter filter = new AdminAccessFilter(properties);
        assertEquals(401, dashboardStatus(filter, "127.0.0.1", null));
        assertEquals(200, dashboardStatus(filter, "127.0.0.1", "expected-key"));
        assertEquals(401, dashboardStatus(filter, "192.168.1.50", null));
        assertEquals(200, dashboardStatus(filter, "192.168.1.50", "expected-key"));
        assertEquals(200, dashboardStatus(filter, "0:0:0:0:0:0:0:1", "expected-key"));
    }

    /**
     * 本地模式（require-key=false）：**白名单与密钥是「与」的关系**，只有回环免密钥。
     *
     * <p>所以白名单内的非回环地址不带密钥仍然是 401——白名单只决定"能不能来试"，
     * 不代替口令。这一条原来是按「白名单即放行」写的，和实现不符（2026-12-12 改）。
     */
    @Test
    void localModeRequiresKeyExceptOnLoopback() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setAdminApiKey("expected-key");
        properties.setAllowedIps("192.168.1.50,127.0.0.1,::1");
        AdminAccessFilter filter = new AdminAccessFilter(properties);
        assertEquals(401, dashboardStatus(filter, "192.168.1.50", null));
        assertEquals(200, dashboardStatus(filter, "192.168.1.50", "expected-key"));
        assertEquals(403, dashboardStatus(filter, "10.0.0.7", "expected-key"));
        assertEquals(200, dashboardStatus(filter, "127.0.0.1", null));
    }

    @Test
    void whitelistDoesNotAllowPasswordlessDashboardAccess() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setAdminApiKey("expected-key");
        properties.setAllowedIps("192.168.1.50");
        AdminAccessFilter filter = new AdminAccessFilter(properties);
        assertEquals(401, dashboardStatus(filter, "192.168.1.50", null));
        assertEquals(200, dashboardStatus(filter, "192.168.1.50", "expected-key"));
    }

    @Test
    void validKeyCannotBypassActiveLockout() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        // 锁定只在"密钥模式"下存在：本地模式回环免密钥，连错口令不会计数（这是有意的）
        properties.setRequireKey(true);
        properties.setAdminApiKey("expected-key");
        AdminAccessFilter filter = new AdminAccessFilter(properties);
        for (int attempt = 0; attempt < 4; attempt++) {
            assertEquals(401, dashboardStatus(filter, "127.0.0.1", "wrong"));
        }
        assertEquals(429, dashboardStatus(filter, "127.0.0.1", "wrong"));
        assertEquals(429, dashboardStatus(filter, "127.0.0.1", "expected-key"));
    }

    private int dashboardStatus(AdminAccessFilter filter, String address, String key) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/admin/overview");
        request.setRemoteAddr(address);
        if (key != null) request.addHeader(AdminAccessFilter.API_KEY_HEADER, key);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void rejectsNonLoopbackManagementRequestWithoutKey() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setRequireKey(true);
        properties.setAdminApiKey("expected-key");
        AdminAccessFilter filter = new AdminAccessFilter(properties);

        MockHttpServletRequest request = managementRequest("192.168.1.50");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(401, response.getStatus());
    }

    @Test
    void acceptsMatchingManagementKey() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setRequireKey(true);
        properties.setAdminApiKey("expected-key");
        AdminAccessFilter filter = new AdminAccessFilter(properties);

        MockHttpServletRequest request = managementRequest("192.168.1.50");
        request.addHeader(AdminAccessFilter.API_KEY_HEADER, "expected-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);

        assertEquals(request, chain.getRequest());
    }

    @Test
    void allowsLoopbackInLocalModeWithoutKey() throws Exception {
        ManagementAccessProperties properties = new ManagementAccessProperties();
        properties.setRequireKey(false);
        properties.setAllowLoopbackWithoutKey(true);
        AdminAccessFilter filter = new AdminAccessFilter(properties);

        MockHttpServletRequest request = managementRequest("127.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);

        assertEquals(request, chain.getRequest());
    }

    private MockHttpServletRequest managementRequest(String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/sim/memories");
        request.setRequestURI("/api/sim/memories");
        request.setRemoteAddr(remoteAddress);
        return request;
    }
}

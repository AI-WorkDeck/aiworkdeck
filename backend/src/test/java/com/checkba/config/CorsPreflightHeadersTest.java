// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 预检放行的请求头清单，必须覆盖客户端真正会发的每一个自定义头。
 *
 * <p>回归背景（dev-board#803）：桌面端 SSE 建连开始携带 {@code X-Client-Instance} 与
 * {@code Last-Event-ID} 之后，页面与后端是两个 origin（页面在 dev/打包端口上，后端在
 * 127.0.0.1:52xx），自定义头必然触发预检。清单里漏掉这两个名字时，<b>整条 SSE 建连被浏览器
 * 拦在预检上</b>——对话完全不出字，而后端日志里干干净净，因为请求根本没到服务器。
 * 本机实测就是这么撞上的，所以这条用例把「客户端发什么」与「预检放行什么」钉在一起。
 */
class CorsPreflightHeadersTest {

    private List<String> allowedHeaders(String origin) throws Exception {
        CorsConfig.CorsPreflightFilter filter =
                new CorsConfig.CorsPreflightFilter(Set.of(), false);
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/agent/connect/conv-1");
        request.addHeader("Origin", origin);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, mock(FilterChain.class));
        String raw = response.getHeader("Access-Control-Allow-Headers");
        assertNotNull(raw, "预检必须回 Access-Control-Allow-Headers");
        return Arrays.stream(raw.split(",")).map(s -> s.trim().toLowerCase(Locale.ROOT)).toList();
    }

    @Test
    @DisplayName("客户端真正会发的自定义头都在预检放行清单里")
    void everyCustomHeaderTheClientSendsIsPreflightAllowed() throws Exception {
        List<String> allowed = allowedHeaders("http://127.0.0.1:5173");
        // 顺序无关，名字必须在。大小写按 HTTP 语义忽略。
        for (String header : List.of(
                "x-session-id",      // 全站鉴权
                "x-cloud-epoch",     // 云写入代次（浏览器/Office跨域）
                "x-mcp-scope",       // MCP 写请求绑定打开配置时的账户
                "x-app-language",    // 界面语言（AppLanguageRequestFilter）
                "x-client-instance", // SSE 窗口身份（dev-board#803）
                "last-event-id",     // SSE 断点续传游标（dev-board#803）
                "content-type",
                "x-awd-recovery-session", "x-awd-recovery-revision", "x-awd-office-loss-consent", "x-awd-office-edit-intent",
                "x-file-offset", "x-file-total-size")) { // 断点续传上传
            assertTrue(allowed.contains(header),
                    "预检放行清单缺少 " + header + "，带这个头的请求会被浏览器拦在预检上；实际清单=" + allowed);
        }
    }

    @Test
    @DisplayName("本地保存带的正文基线头（X-AWD-Text-Baseline / X-AWD-Baseline-Sha）能过预检")
    void textBaselineHeadersPassPreflight() throws Exception {
        CorsConfig.CorsPreflightFilter filter =
                new CorsConfig.CorsPreflightFilter(Set.of(), false);
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/files/1/content");
        request.addHeader("Origin", "http://127.0.0.1:5173");
        request.addHeader("Access-Control-Request-Method", "PUT");
        request.addHeader("Access-Control-Request-Headers", "X-AWD-Text-Baseline, X-AWD-Baseline-Sha");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, mock(FilterChain.class));

        assertEquals(200, response.getStatus());
        assertEquals("http://127.0.0.1:5173", response.getHeader("Access-Control-Allow-Origin"));
        List<String> allowed = Arrays.stream(response.getHeader("Access-Control-Allow-Headers").split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT)).toList();
        for (String header : List.of("x-awd-text-baseline", "x-awd-baseline-sha")) {
            assertTrue(allowed.contains(header),
                    "预检放行清单缺少 " + header + "，带正文基线的保存会被浏览器拦在预检上；实际清单=" + allowed);
        }
    }

    @Test
    @DisplayName("不受信来源仍不回显 Origin，放行清单不是放开跨域的口子")
    void untrustedOriginStillGetsNoAllowOrigin() throws Exception {
        CorsConfig.CorsPreflightFilter filter =
                new CorsConfig.CorsPreflightFilter(Set.of(), false);
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/agent/connect/conv-1");
        request.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, mock(FilterChain.class));

        assertNull(response.getHeader("Access-Control-Allow-Origin"));
        assertNull(response.getHeader("Access-Control-Allow-Credentials"));
    }

    // ---------------------------------------------------------------- 网页版来源（W1）

    private static org.springframework.core.env.StandardEnvironment cloudProfile() throws Exception {
        var env = new org.springframework.core.env.StandardEnvironment();
        for (var source : new org.springframework.boot.env.YamlPropertySourceLoader().load("cloud",
                new org.springframework.core.io.ClassPathResource("application-cloud.yml"))) {
            env.getPropertySources().addFirst(source);
        }
        env.getPropertySources().addLast(com.checkba.brand.BrandTestSupport.defaultBrandProperties());
        return env;
    }

    @Test
    @DisplayName("云后端 CORS 精确列出网页版来源，Office 插件来源保留，绝不开 allow-all、不用通配")
    void cloudProfileListsWebOriginsExplicitly() throws Exception {
        var env = cloudProfile();
        Set<String> web = CorsConfig.parseOrigins(env.getProperty("security.cors.web-origins"));
        Set<String> allowed = CorsConfig.parseOrigins(env.getProperty("security.cors.allowed-origins"));
        assertEquals(Set.of("https://www.aiworkdeck.com", "https://www.workdeck.ai"), web);
        assertEquals(Set.of("https://addin.aiworkdeck.com", "https://www.aiworkdeck.com", "https://www.workdeck.ai"),
                allowed);
        assertNotEquals("true", env.getProperty("security.cors.allow-all"));
        for (String origin : allowed) {
            assertFalse(origin.contains("*"), origin);
            assertTrue(origin.startsWith("https://"), origin);
        }
    }

    @Test
    @DisplayName("网页版来源拿到 CORS 回显与 SSE 所需的预检头，未列出的来源拿不到")
    void webOriginGetsCorsAndUnlistedOriginsDoNot() throws Exception {
        Set<String> allowed = CorsConfig.parseOrigins(cloudProfile().getProperty("security.cors.allowed-origins"));
        CorsConfig.CorsPreflightFilter filter = new CorsConfig.CorsPreflightFilter(allowed, false);
        for (String origin : List.of("https://www.aiworkdeck.com", "https://www.workdeck.ai")) {
            MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/agent/chat");
            request.addHeader("Origin", origin);
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, mock(FilterChain.class));
            assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"));
            String headers = response.getHeader("Access-Control-Allow-Headers").toLowerCase(Locale.ROOT);
            for (String h : List.of("x-session-id", "x-cloud-epoch", "x-file-offset", "x-client-instance", "last-event-id")) {
                assertTrue(headers.contains(h), h);
            }
        }
        for (String origin : List.of("https://evil.example", "https://www.aiworkdeck.com.evil.example",
                "http://www.aiworkdeck.com", "https://aiworkdeck.com", "null")) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agent/chat");
            request.addHeader("Origin", origin);
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, mock(FilterChain.class));
            assertNull(response.getHeader("Access-Control-Allow-Origin"), origin);
        }
    }
}

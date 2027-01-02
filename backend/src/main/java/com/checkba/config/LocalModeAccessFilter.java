// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import com.checkba.util.AppLocale;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Set;

/** Per-request desktop admission. Server mode retains its own authentication.
 * The launch-token boundary verifies: loopback peer and Host,
 * browser Origin, then a per-launch secret or independently validated device credential.
 * An unconfigured local backend fails closed; OAuth GET callbacks validate one-use state.
 */
@Component
@Slf4j
public class LocalModeAccessFilter implements Filter, Ordered {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Map<String, String>> TEXTS = loadTexts();

    private static Map<String, Map<String, String>> loadTexts() {
        try (var input = LocalModeAccessFilter.class.getResourceAsStream("/i18n/local-access.json")) {
            if (input == null) throw new IllegalStateException("Local access messages missing");
            return com.checkba.brand.BrandConfig.get().resolveAll(
                    JSON.readValue(input, new TypeReference<Map<String, Map<String, String>>>() { }));
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }

    /** 反代痕迹头：单机模式下出现任何一个都说明请求不是渲染进程直连过来的。 */
    private static final Set<String> PROXY_HEADERS = Set.of(
            "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto",
            "X-Forwarded-Port", "X-Real-IP", "Forwarded");

    /** 桌面壳加在自家请求上的启动令牌请求头。 */
    public static final String TOKEN_HEADER = "X-AWD-Local-Token";

    /** 回环主机名（Host / Origin 里只认这三种写法）。 */
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");

    /**
     * OAuth 回调：授权服务器经系统浏览器跳回，带不了令牌，Origin 是授权服务器（form_post 时会带）。
     * 只回应 GET，靠一次性 state 绑定；Host 校验照常。
     */
    private static final Set<String> OAUTH_CALLBACKS = Set.of("/api/mcp/oauth/callback", "/api/plugins/oauth/callback");

    private final boolean localMode;
    private final Set<String> allowedOrigins;
    private final byte[] accessToken;
    private volatile java.util.function.Predicate<String> deviceVerifier = token -> false;
    private volatile java.util.function.Predicate<String> mcpVerifier = token -> false;
    private volatile java.util.function.Predicate<String> planVerifier = token -> false;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMcpTokens(com.checkba.service.mcpserver.LocalMcpServerSettings settings) {
        setMcpVerifier(settings::verify);
    }

    void setMcpVerifier(java.util.function.Predicate<String> verifier) { this.mcpVerifier = verifier; }

    private boolean hasMcpToken(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod()) || !"/mcp".equals(request.getRequestURI())
                || request.getHeader("Origin") != null) return false;
        String auth = request.getHeader("Authorization");
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                && mcpVerifier.test(auth.substring(7).trim());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanTokens(com.checkba.service.ai.own.plan.PlanMcpRegistry registry) {
        setPlanVerifier(registry::verifyToken);
    }

    void setPlanVerifier(java.util.function.Predicate<String> verifier) { this.planVerifier = verifier; }

    /**
     * 用户套餐的官方程序取工具用的临时令牌：只对这一个路径有效，一轮对话结束就作废。
     * GET、DELETE 也放到端点去，由它回 405；官方程序会先试 GET，收到 403 会当成没有权限。
     */
    private boolean hasPlanToken(HttpServletRequest request) {
        if (!com.checkba.service.ai.own.plan.PlanMcpEndpoint.PATH.equals(request.getRequestURI())
                || request.getHeader("Origin") != null) return false;
        String auth = request.getHeader("Authorization");
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                && planVerifier.test(auth.substring(7).trim());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDeviceTokens(com.checkba.service.DeviceTokenService tokens) {
        setDeviceVerifier(token -> tokens.resolveUserId(token) != null);
    }

    void setDeviceVerifier(java.util.function.Predicate<String> verifier) {
        this.deviceVerifier = verifier;
    }

    boolean hasLaunchToken(HttpServletRequest request) {
        return accessToken != null && tokenMatches(request.getHeader(TOKEN_HEADER));
    }

    private boolean hasDeviceToken(HttpServletRequest request) {
        String token = request.getHeader("X-Session-Id");
        // Basic is a credential only on the existing Git protocol routes.
        if (request.getRequestURI().startsWith("/git/")) {
            if (!gitRoute(request)) return false;
            String auth = request.getHeader("Authorization");
            if (auth == null || !auth.startsWith("Basic ")) return false;
            try {
                String decoded = new String(java.util.Base64.getDecoder().decode(auth.substring(6)), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon < 0) return false;
                token = decoded.substring(colon + 1);
            } catch (IllegalArgumentException invalid) { return false; }
        }
        if (!request.getRequestURI().startsWith("/git/") && !deviceRoute(request)) return false;
        return token != null && token.startsWith("awdt_") && deviceVerifier.test(token);
    }

    private static boolean gitRoute(HttpServletRequest request) {
        String path = request.getRequestURI(), method = request.getMethod();
        String repo = "/git/(?:[0-9]+|(?:user|project)-[0-9]+-memory)\\.git/";
        if (method.equals("GET") && path.matches(repo + "(?:info/refs|awd-cloud-state)")) return true;
        if (method.equals("POST") && path.matches(repo + "git-(?:upload|receive)-pack")) return true;
        String objects = "/git/[0-9]+\\.git/awd-objects/";
        return method.equals("GET") && path.matches(objects + "(?:capabilities|[a-fA-F0-9]{64}(?:/parts/[0-9]+)?)")
                || method.equals("PUT") && path.matches(objects + "[a-fA-F0-9]{64}/parts/[0-9]+")
                || method.equals("POST") && path.matches(objects + "[a-fA-F0-9]{64}/complete");
    }

    // Existing connected-client API families retain their controller-level user/project checks.
    // Desktop controls (filesystem opening, local-core, MCP configuration, token issuance) require the launch token.
    private static boolean deviceRoute(HttpServletRequest request) {
        String path = request.getRequestURI(), method = request.getMethod();
        if (path.contains("%") || path.contains(";") || path.contains("//") || path.contains("/./") || path.contains("/../") || path.contains("\\")) return false;
        if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").contains(method)) return false;
        if (path.equals("/api/auth/me") || path.equals("/api/skills/list") || path.equals("/api/projects/my")
                || path.equals("/api/projects/addin-links") || path.equals("/api/platform-ai/key/status"))
            return method.equals("GET") || method.equals("HEAD");
        if (path.equals("/api/auth/logout") || path.equals("/api/projects/ensure-addin-default")
                || path.equals("/api/projects/ensure-addin-link") || path.equals("/api/platform-ai/key/refresh")
                || path.equals("/api/voice/dictate")) return method.equals("POST");
        if (path.equals("/api/projects")) return method.equals("POST");
        return path.matches("/api/(projects|files)/[0-9]+(?:/.*)?")
                || path.startsWith("/api/addin/") || path.startsWith("/api/mobile/")
                || path.startsWith("/api/agent/") || path.startsWith("/api/ai/");
    }

    public LocalModeAccessFilter(boolean localMode, String allowedOriginsCsv, boolean allowAll) {
        this(localMode, allowedOriginsCsv, allowAll, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LocalModeAccessFilter(
            @Value("${security.local-mode:false}") boolean localMode,
            @Value("${security.cors.allowed-origins:}") String allowedOriginsCsv,
            @Value("${security.cors.allow-all:false}") boolean allowAll,
            @Value("${AWD_BACKEND_ACCESS_TOKEN:}") String accessToken) {
        this.localMode = localMode;
        this.allowedOrigins = CorsConfig.parseOrigins(allowedOriginsCsv);
        String t = accessToken == null ? "" : accessToken.trim();
        this.accessToken = t.isEmpty() ? null : t.getBytes(StandardCharsets.UTF_8);
    }

    /** 抢在 CorsConfig 之前跑：被拒的请求不该拿到任何 CORS 响应头。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        if (!localMode || !(req instanceof HttpServletRequest request)) {
            chain.doFilter(req, res);
            return;
        }
        String denial = denialReason(request);
        if (denial != null) {
            log.warn("单机模式拒绝请求: {} {} remoteAddr={} origin={} 原因={}",
                    request.getMethod(), request.getRequestURI(), request.getRemoteAddr(),
                    request.getHeader("Origin"), denial);
            reject((HttpServletResponse) res, denial, request.getHeader("X-App-Language"));
            return;
        }
        chain.doFilter(req, res);
    }

    /** 返回稳定的拒绝原因代码；null 表示放行。包可见供单测直接驱动。 */
    String denialReason(HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            return "LOCAL_PEER_REQUIRED";
        }
        for (String header : PROXY_HEADERS) {
            if (request.getHeader(header) != null) {
                return "PROXY_REJECTED";
            }
        }
        if (!hostIsLoopback(request)) {
            return "LOOPBACK_HOST_REQUIRED";
        }
        String method = request.getMethod() == null
                ? "" : request.getMethod().toUpperCase(Locale.ROOT);
        String origin = request.getHeader("Origin");
        // 缺 Origin = 同源 / 非浏览器客户端；有 Origin 则不论方法都必须是应用自己的来源。
        boolean oauthCallback = "GET".equals(method) && OAUTH_CALLBACKS.contains(request.getRequestURI());
        if (origin != null && !origin.isEmpty() && !oauthCallback && !originAllowed(request, method, origin)) {
            return "ORIGIN_REJECTED";
        }
        if (!"OPTIONS".equals(method) && !oauthCallback
                && !hasLaunchToken(request) && !hasDeviceToken(request) && !hasMcpToken(request)
                && !hasPlanToken(request)) {
            return "LOCAL_CREDENTIAL_REQUIRED";
        }
        return null;
    }

    private boolean originAllowed(HttpServletRequest request, String method, String origin) {
        // Explicit origins support installed Office/WPS add-ins. Credentials remain mandatory.
        if (allowedOrigins.contains(origin)) return true;
        if (CorsConfig.localAddinOrigins().contains(origin)) return true;
        // Packaged file:// and sandbox plugin requests have an opaque origin. This grants
        // no authority: every non-preflight request still needs a valid credential.
        if ("null".equals(origin)) return true;
        if (isLoopbackOrigin(origin) && ("OPTIONS".equals(method) || hasDeviceToken(request))) return true;
        return isOwnOrigin(request, origin);
    }

    private static boolean isLoopbackOrigin(String origin) {
        try {
            java.net.URI uri = java.net.URI.create(origin);
            return Set.of("http", "https").contains(uri.getScheme()) && LOOPBACK_HOSTS.contains(uri.getHost())
                    && uri.getRawUserInfo() == null && (uri.getRawPath() == null || uri.getRawPath().isEmpty())
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    /** Origin 是不是后端自己（回环主机名 + 本连接器端口，或经网关转发时的对外端口）。 */
    private static boolean isOwnOrigin(HttpServletRequest request, String origin) {
        if (!origin.startsWith("http://")) return false;
        HostPort hp = HostPort.parse(origin.substring("http://".length()), 80);
        return hp != null && LOOPBACK_HOSTS.contains(hp.host())
                && (hp.port() == request.getLocalPort() || hp.port() == request.getServerPort());
    }

    /**
     * Host 头必须是回环主机名，端口必须是本连接器真实监听的端口（getLocalPort；
     * 私有连接器设了 proxyPort，getServerPort 不可靠）。HTTP/1.0 不带 Host 时退回 Servlet 解析值。
     */
    private static boolean hostIsLoopback(HttpServletRequest request) {
        String raw = request.getHeader("Host");
        HostPort hp = raw == null || raw.isEmpty()
                ? new HostPort(String.valueOf(request.getServerName()).toLowerCase(Locale.ROOT), request.getServerPort())
                : HostPort.parse(raw, 80);
        return hp != null && LOOPBACK_HOSTS.contains(hp.host()) && hp.port() == request.getLocalPort();
    }

    private boolean tokenMatches(String presented) {
        if (presented == null || presented.isEmpty()) return false;
        return java.security.MessageDigest.isEqual(accessToken, presented.trim().getBytes(StandardCharsets.UTF_8));
    }

    /** "host[:port]"（IPv6 带方括号）。畸形值返回 null。 */
    record HostPort(String host, int port) {
        static HostPort parse(String value, int defaultPort) {
            String v = value.trim().toLowerCase(Locale.ROOT);
            if (v.isEmpty() || v.contains("/") || v.contains("@")) return null;
            String host;
            String port = null;
            if (v.startsWith("[")) {
                int end = v.indexOf(']');
                if (end < 0) return null;
                host = v.substring(0, end + 1);
                String rest = v.substring(end + 1);
                if (!rest.isEmpty()) {
                    if (!rest.startsWith(":")) return null;
                    port = rest.substring(1);
                }
            } else {
                int colon = v.indexOf(':');
                if (colon != v.lastIndexOf(':')) return null;
                host = colon < 0 ? v : v.substring(0, colon);
                if (colon >= 0) port = v.substring(colon + 1);
            }
            if (port == null) return new HostPort(host, defaultPort);
            if (!port.matches("[0-9]{1,5}")) return null;
            return new HostPort(host, Integer.parseInt(port));
        }
    }

    /**
     * 对端是否回环。remoteAddr 是字面量 IP，{@code getByName} 不会触发 DNS 查询。
     * 解析不出来（畸形值）按非回环处理——安全侧的默认拒绝。
     */
    private static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isEmpty()) return false;
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static void reject(HttpServletResponse response, String reason, String language) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        // Admission runs before MVC/language filters; use only the static locale catalog.
        String message = TEXTS.get("localAccessDenied").get(AppLocale.fromCode(language).code());
        JSON.writeValue(response.getWriter(), Map.of("code", -1, "reason", reason,
                "messageKey", "localAccessDenied", "message", message));
    }

    @Override
    public void init(FilterConfig filterConfig) {}

    @Override
    public void destroy() {}
}

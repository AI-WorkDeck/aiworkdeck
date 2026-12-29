// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.SsrfGuard;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 桌面端 browse_url 不在运行时下载浏览器（dev-board#1951）：Playwright 只带「跳过下载」启动，
 * 用本机 Edge/Chrome；都没有时退回纯 HTTP 抓取，重定向逐跳过守卫。
 */
class WebToolsDesktopBrowseTest {

    private HttpServer server;
    private String base;
    private final OkHttpClient client = new OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS).build();
    /** 测试服务器在回环上；真守卫会拦回环，这里只拦 /internal 来模拟「跳到内网」。 */
    private final Function<String, SsrfGuard.Target> guard = u -> u.contains("/internal")
            ? new SsrfGuard.Target("Error: blocked target", List.of())
            : new SsrfGuard.Target(null, List.of(InetAddress.getLoopbackAddress()));

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        respond("/page", 200, "text/html; charset=utf-8",
                "<html><head><title>Liability caps</title><script>var x=1;</script></head>"
                        + "<body><nav>menu</nav><p>Caps are enforceable if reasonable.</p></body></html>");
        respond("/text", 200, "text/plain", "plain statute text");
        respond("/pdf", 200, "application/pdf", "%PDF-1.7");
        respond("/missing", 404, "text/html", "nope");
        redirect("/hop", "/page");
        redirect("/to-internal", "/internal/admin");
        redirect("/loop", "/loop");
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void respond(String path, int code, String type, String body) {
        server.createContext(path, ex -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(code, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
    }

    private void redirect(String path, String to) {
        server.createContext(path, ex -> {
            ex.getResponseHeaders().add("Location", to);
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
    }

    @Test
    @DisplayName("桌面端建 Playwright 一律带 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1，不在运行时下载浏览器")
    void desktopPlaywrightNeverDownloadsBrowsers() {
        assertEquals("1", WebTools.desktopCreateOptions().env.get(WebTools.SKIP_BROWSER_DOWNLOAD_ENV));
    }

    @Test
    @DisplayName("本机浏览器顺序：Windows 先 Edge，macOS 先 Chrome")
    void systemBrowserOrderPerOs() {
        assertEquals(List.of("msedge", "chrome"), WebTools.systemBrowserChannels("Windows 11"));
        assertEquals(List.of("chrome", "msedge"), WebTools.systemBrowserChannels("Mac OS X"));
        assertEquals(List.of("chrome", "msedge"), WebTools.systemBrowserChannels(null));
    }

    @Test
    @DisplayName("纯 HTTP 退路：读到标题与正文，去掉脚本和导航")
    void plainFetchExtractsReadableText() {
        String out = WebTools.fetchWithoutBrowser(client, base + "/page", guard);
        assertTrue(out.startsWith("Page Title: Liability caps"), out);
        assertTrue(out.contains("Caps are enforceable if reasonable."), out);
        assertFalse(out.contains("var x=1"), out);
        assertFalse(out.contains("menu"), out);
        assertTrue(WebTools.fetchWithoutBrowser(client, base + "/text", guard).contains("plain statute text"));
    }

    @Test
    @DisplayName("纯 HTTP 退路：跟随重定向，但每一跳都过守卫，跳内网即拦")
    void plainFetchChecksGuardOnEveryRedirectHop() {
        assertTrue(WebTools.fetchWithoutBrowser(client, base + "/hop", guard).contains("Caps are enforceable"));
        assertEquals("Error: blocked target", WebTools.fetchWithoutBrowser(client, base + "/to-internal", guard));
        assertTrue(WebTools.fetchWithoutBrowser(client, base + "/loop", guard).contains("too many redirects"));
    }

    @Test
    @DisplayName("纯 HTTP 退路：连的是守卫校验过的那个地址，不再解析第二次（防 DNS 重绑定）")
    void plainFetchConnectsToTheCheckedAddress() {
        // .invalid 永远解析不出来：读得到正文，说明用的是守卫给的地址
        // 直连才由我们解析：开发机设了系统代理时，域名会交给代理去解析
        OkHttpClient direct = client.newBuilder().proxy(java.net.Proxy.NO_PROXY).build();
        String out = WebTools.fetchWithoutBrowser(direct, "http://rebind.invalid:" + server.getAddress().getPort() + "/page", guard);
        assertTrue(out.contains("Caps are enforceable"), out);
    }

    @Test
    @DisplayName("纯 HTTP 退路：4xx 与非网页都报错，不伪装成空页面")
    void plainFetchReportsErrorsInsteadOfEmptyContent() {
        String missing = WebTools.fetchWithoutBrowser(client, base + "/missing", guard);
        assertTrue(missing.contains("HTTP 404") && missing.contains("NOT loaded"), missing);
        String pdf = WebTools.fetchWithoutBrowser(client, base + "/pdf", guard);
        assertTrue(pdf.contains("not a web page") && pdf.contains("NOT loaded"), pdf);
    }
}

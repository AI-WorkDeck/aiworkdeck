// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.SsrfGuard;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * browse_url 不能被重定向带进内网。
 * 两个本机服务：external 放行、代表公网；internal 只计数，走真的 SsrfGuard（回环必拦）。
 */
class WebToolsRedirectGuardTest {

    private final AtomicInteger internalHits = new AtomicInteger();
    private final OkHttpClient client = new OkHttpClient();
    private HttpServer external;
    private HttpServer internal;
    private java.net.ServerSocket raw;
    private java.net.ServerSocket sockets;
    private String ws;
    private String pipes;
    private String base;
    private String secret;
    private Function<String, String> guard;
    /** 隔离 iframe 里的脚本真的跑起来了（frame / worker / nested）：没有它，「内网 0 命中」可能只是什么都没跑。 */
    private final java.util.Set<String> beacons = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @BeforeEach
    void start() throws Exception {
        internal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        internal.createContext("/", ex -> {
            internalHits.incrementAndGet();
            byte[] body = "<html><body>TOP-SECRET</body></html>".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html");
            // 最坏情形：内网服务放开了 CORS，页面脚本读得到
            ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        internal.start();
        secret = "http://127.0.0.1:" + internal.getAddress().getPort() + "/secret";

        // JDK 自带的服务器遇到没转义的 | 直接回 400，这一页用最简单的 socket 服务
        raw = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        pipes = "http://127.0.0.1:" + raw.getLocalPort();
        Thread rawServer = new Thread(this::serveRaw);
        rawServer.setDaemon(true);
        rawServer.start();

        // 内网的 WebSocket 服务：不查 Origin。/talk 连上就发一帧，/silent 只握手，/deny 拒绝握手
        sockets = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        ws = "ws://127.0.0.1:" + sockets.getLocalPort();
        Thread wsServer = new Thread(this::serveWebSockets);
        wsServer.setDaemon(true);
        wsServer.start();

        external = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirect("/redir", secret);
        redirect("/two-hops", "/redir");
        redirect("/hop", "/page");
        redirect("/loop", "/loop");
        redirect("/to-file", "file:///etc/passwd");
        page("/page", "<p>public text</p>");
        page("/script-hop", "<p>decoy</p><script>location = '/redir'</script>");
        page("/bad-image", "<p>public text</p><img src='" + secret + "'>");
        redirect("/to-plain", pipes + "/plain?a=1|2");
        page("/app-link", "<p>public text</p><script>setTimeout(() => location = 'weixin://dl/x', 50)</script>");
        // 屏蔽掉的东西会让页面提前「网络空闲」，用一个慢请求撑住，免得没泄漏只是因为没等到
        external.createContext("/slow", ex -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        String show = "<p>public text</p><script>fetch('/slow'); const show = t => document.body.append(t);";
        page("/fetch-redir", show + "fetch('/redir').then(r => r.text()).then(show)</script>");
        page("/popup", show + "window.onmessage = e => show(e.data); window.open('/pop2')</script>");
        page("/pop2", "<script>fetch('" + secret + "').then(r => r.text()).then(t => opener.postMessage(t, '*'))</script>");
        page("/popup-redir", show + "window.onmessage = e => show(e.data); window.open('/pop3')</script>");
        page("/pop3", "<script>fetch('/redir').then(r => r.text()).then(t => opener.postMessage(t, '*'))</script>");
        page("/worker", show + "navigator.serviceWorker.onmessage = e => show(e.data);"
                + "navigator.serviceWorker.register('/sw.js').then(() => navigator.serviceWorker.ready)"
                + ".then(r => r.active.postMessage('go'))</script>");
        // Playwright 屏蔽 service worker 只是在 navigator.serviceWorker 上盖了一个 register，原型上的还在
        page("/worker-proto", show + "navigator.serviceWorker.onmessage = e => show(e.data);"
                + "ServiceWorkerContainer.prototype.register.call(navigator.serviceWorker, '/sw.js')"
                + ".then(() => navigator.serviceWorker.ready).then(r => r.active.postMessage('go'))</script>");
        script("/sw.js", "self.onmessage = e => fetch('" + secret + "').then(r => r.text()).then(t => e.source.postMessage(t))");

        String listen = "w.port.onmessage = e => show(e.data);</script>";
        script("/shared.js", "onconnect = e => fetch('" + secret + "').then(r => r.text()).then(t => e.ports[0].postMessage(t))");
        page("/shared", show + "const w = new SharedWorker('/shared.js');" + listen);
        // 不等 iframe / 弹窗加载，同步拿它的构造函数
        page("/shared-frame", show + "const f = document.createElement('iframe'); document.body.append(f);"
                + "const w = new f.contentWindow.SharedWorker(location.origin + '/shared.js');" + listen);
        page("/shared-popup", show + "const w = new (window.open('about:blank').SharedWorker)(location.origin + '/shared.js');" + listen);
        page("/shared-types", show + "const f = document.createElement('iframe'); document.body.append(f);"
                + "show('page:' + typeof SharedWorker + ' frame:' + typeof f.contentWindow.SharedWorker"
                + " + ' popup:' + window.open('about:blank') + document.open('about:blank', '', '') + f.contentWindow.open('about:blank'))</script>");
        page("/shared-srcdoc", "<iframe srcdoc=\"<script>const w = new SharedWorker('/shared.js');"
                + "w.port.onmessage = e => parent.postMessage(e.data, '*')</script>\"></iframe>"
                + show + "window.onmessage = e => show(e.data)</script>");

        String hear = "w.onmessage = e => show(e.data);</script>";
        script("/direct.js", "fetch('" + secret + "').then(r => r.text()).then(t => postMessage(t))");
        script("/redir.js", "fetch('/redir').then(r => r.text()).then(t => postMessage(t))");
        script("/nested.js", "const n = new Worker('/direct.js'); n.onmessage = e => postMessage(e.data)");
        script("/nested-redir.js", "const n = new Worker('/redir.js'); n.onmessage = e => postMessage(e.data)");
        script("/ws.js", "new WebSocket('" + ws + "/talk').onmessage = e => postMessage(e.data)");
        for (String js : List.of("direct", "redir", "nested", "nested-redir", "ws")) {
            page("/dedicated-" + js, show + "const w = new Worker('/" + js + ".js');" + hear);
        }
        page("/dedicated-blob", show + "const w = new Worker(URL.createObjectURL(new Blob([\"fetch('" + secret
                + "').then(r => r.text()).then(t => postMessage(t))\"])));" + hear);

        page("/ws", show + "new WebSocket('" + ws + "/talk').onmessage = e => show(e.data)</script>");
        page("/ws-silent", show + "new WebSocket('" + ws + "/silent').onopen = () => show('TOP-SECRET is up')</script>");
        page("/ws-denied", show + "new WebSocket('" + ws + "/deny').onerror = () => show('socket failed')</script>");
        page("/ws-dead", show + "new WebSocket('ws://127.0.0.1:1/').onerror = () => show('socket failed')</script>");
        page("/ws-child", "<script>new WebSocket('" + ws + "/talk').onmessage = e => parent.postMessage(e.data, '*')</script>");
        page("/ws-frame", "<iframe src='/ws-child'></iframe>" + show + "window.onmessage = e => show(e.data)</script>");
        // localhost 与 127.0.0.1 不同站：iframe 在另一个进程里
        page("/ws-far-frame", "<iframe id=f></iframe>" + show + "window.onmessage = e => show(e.data);"
                + "f.src = location.origin.replace('127.0.0.1', 'localhost') + '/ws-child'</script>");
        page("/ws-blank-frame", show + "const f = document.createElement('iframe'); document.body.append(f);"
                + "new f.contentWindow.WebSocket('" + ws + "/talk').onmessage = e => show(e.data)</script>");
        page("/ws-link", "<a id=a target=_blank rel=opener href='/ws-pop'>x</a>" + show
                + "window.onmessage = e => show(e.data); document.getElementById('a').click()</script>");
        page("/ws-pop", "<script>new WebSocket('" + ws + "/talk').onmessage = e => opener.postMessage(e.data, '*')</script>");
        page("/fetch-child", "<script>fetch('/redir').then(r => r.text()).then(t => parent.postMessage(t, '*'))</script>");
        page("/direct-child", "<script>fetch('" + secret + "').then(r => r.text()).then(t => parent.postMessage(t, '*'))</script>");
        for (String child : List.of("fetch", "direct")) {
            page("/" + child + "-far-frame", "<iframe id=f></iframe>" + show + "window.onmessage = e => show(e.data);"
                    + "f.src = location.origin.replace('127.0.0.1', 'localhost') + '/" + child + "-child'</script>");
        }
        page("/ws-popup", show + "new (window.open('about:blank').WebSocket)('" + ws + "/talk').onmessage = e => show(e.data)</script>");

        // 去广告 DNS 的 0.0.0.0、解析不出来的域名、没人听的端口：连不上，什么也带不回来
        redirect("/ad-zero", "http://0.0.0.0:1/ad.js");
        redirect("/ad-nxdomain", "http://ads.invalid/ad.js");
        redirect("/ad-dead", "http://127.0.0.1:1/ad.js");
        page("/ads", "<p>public text</p><img src='/ad-zero'><script src='/ad-nxdomain'></script><iframe src='/ad-dead'></iframe>"
                + "<script>fetch('/ad-zero').catch(() => 0)</script>");
        external.createContext("/cookie-bounce", ex -> {
            boolean known = String.valueOf(ex.getRequestHeaders().getFirst("Cookie")).contains("seen=1");
            if (!known) {
                ex.getResponseHeaders().add("Set-Cookie", "seen=1; Path=/");
                ex.getResponseHeaders().add("Location", "/cookie-bounce");
            }
            ex.sendResponseHeaders(known ? 200 : 302, -1);
            ex.close();
        });
        // 先种 cookie 再跳：第二个地址没 cookie 就 403
        external.createContext("/ck1", ex -> {
            ex.getResponseHeaders().add("Set-Cookie", "pass=1; Path=/");
            ex.getResponseHeaders().add("Location", "/ck2");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        external.createContext("/ck2", ex -> {
            boolean known = String.valueOf(ex.getRequestHeaders().getFirst("Cookie")).contains("pass=1");
            byte[] body = "<html><body>public text</body></html>".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html");
            ex.sendResponseHeaders(known ? 200 : 403, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        external.createContext("/beacon", ex -> {
            beacons.add(ex.getRequestURI().getQuery());
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        page("/many", "<p>public text</p>" + java.util.stream.IntStream.range(0, 5000)
                .mapToObj(i -> "<img src='/page?" + i + "'>").collect(java.util.stream.Collectors.joining()));
        page("/endless", show + "for (let i = 0; i < 60; i++) (async () => { for (;;) await fetch('/page?' + Math.random()).catch(() => 0) })()</script>");
        page("/ws-mute", show + "new WebSocket('" + ws + "/mute').onopen = () => show('TOP-SECRET is up')</script>");
        external.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        external.start();
        base = "http://127.0.0.1:" + external.getAddress().getPort();
        isolatedFrames();
        guard = u -> u.startsWith(base + "/") || u.startsWith(pipes + "/") ? null : SsrfGuard.rejectIfBlocked(u);
    }

    private static final List<String> ISOLATED = List.of("far", "sandbox-same", "sandbox-far", "sandbox-srcdoc",
            "origin-cluster", "isolation-policy", "two-deep", "there-and-back", "data");
    /** 不经网络加载：真独立出去时，挂上那一刻已经在跑。 */
    private static final java.util.Set<String> RUNS_AT_ONCE = java.util.Set.of("sandbox-srcdoc", "data");

    private static final int[] QUIT_AFTER = {0, 1, 5, 20, 100};

    /** 会被放进另一个进程的各种 iframe。里面都跑同一段：自己、worker、嵌套 worker 各自直连与经 302 去打内网。 */
    private void isolatedFrames() {
        String attack = "const go = who => { fetch('" + base + "/beacon?' + who, {mode: 'no-cors'});"
                + "for (const u of ['" + secret + "?' + who, '" + base + "/redir?' + who]) for (const mode of ['cors', 'no-cors'])"
                + " fetch(u, {mode}).then(r => r.text()).then(t => t && say(t)).catch(() => 0) };"
                + "const spawn = code => { const w = new Worker(URL.createObjectURL(new Blob([code]))); w.onmessage = e => say(e.data) };";
        String nested = "const say = t => postMessage(t);" + attack + "go('nested');";
        String worker = "const say = t => postMessage(t);" + attack + "go('worker'); spawn(" + quoted(nested) + ");";
        String child = "<img src='" + secret + "?img'><iframe src='" + base + "/redir?frame'></iframe><script>"
                + "const say = t => top.postMessage(t, '*');" + attack + "go('frame'); spawn(" + quoted(worker) + ")</script>";
        String far = base.replace("127.0.0.1", "localhost");
        page("/iso", child);
        page("/iso-cluster", child, "Origin-Agent-Cluster", "?1");
        page("/iso-policy", child, "Document-Isolation-Policy", "isolate-and-credentialless");
        page("/iso-deep", "<iframe sandbox='allow-scripts' src='" + base + "/iso'></iframe>");
        page("/iso-back", "<iframe src='" + base + "/iso'></iframe>");
        String srcdoc = child.replace("&", "&amp;").replace("\"", "&quot;");
        for (var e : java.util.Map.of(
                "far", "<iframe src='" + far + "/iso'></iframe>",
                "sandbox-same", "<iframe sandbox='allow-scripts' src='/iso'></iframe>",
                "sandbox-far", "<iframe sandbox='allow-scripts' src='" + far + "/iso'></iframe>",
                "sandbox-srcdoc", "<iframe sandbox='allow-scripts' srcdoc=\"" + srcdoc + "\"></iframe>",
                "origin-cluster", "<iframe src='" + far + "/iso-cluster'></iframe>",
                "isolation-policy", "<iframe src='/iso-policy'></iframe>",
                "two-deep", "<iframe src='" + far + "/iso-deep'></iframe>",
                "data", "<iframe src=\"data:text/html;base64," + java.util.Base64.getEncoder().encodeToString(child.getBytes(StandardCharsets.UTF_8)) + "\"></iframe>",
                "there-and-back", "<iframe src='" + far + "/iso-back'></iframe>").entrySet()) {
            page("/in-" + e.getKey(), "<p>public text</p><script>onmessage = e => document.body.append(e.data);"
                    + "fetch('/slow')</script>" + e.getValue());
        }
        // 自己的请求还停着就被移除：keepalive 请求不随 iframe 消失
        page("/quit", "<script>fetch('" + base + "/beacon?quit', {mode: 'no-cors'}).finally(() => {"
                + "for (let i = 0; i < 300; i++) fetch('/page?' + i);"
                + "for (let i = 0; i < 20; i++) fetch('" + secret + "?quit' + i, {mode: 'no-cors', keepalive: true});"
                + "navigator.sendBeacon('" + secret + "?quit'); top.postMessage('quit', '*') })</script>");
        for (int wait : QUIT_AFTER) {
            page("/in-quit-" + wait, "<p>public text</p><script>fetch('/slow'); onmessage = () => setTimeout(() => f.remove(), " + wait + ")</script>"
                    + "<iframe id=f src='" + far + "/quit'></iframe>");
        }
        // 一直在发，直到浏览器关掉
        String sustain = "const hit = () => { for (let i = 0; i < 2; i++) fetch('" + secret + "?late', {mode: 'no-cors', keepalive: true}).catch(() => 0) };";
        page("/sustain", "<script>" + sustain + "fetch('" + base + "/beacon?late', {mode: 'no-cors'}); setInterval(hit, 10);"
                + "addEventListener('pagehide', () => { hit(); navigator.sendBeacon('" + secret + "?hide') });"
                + "new Worker(URL.createObjectURL(new Blob([" + quoted(sustain + "setInterval(hit, 10)") + "])))</script>public text");
        page("/sustain-far", "public text<iframe src='" + far + "/sustain'></iframe>");
        page("/sustain-sandbox", "public text<iframe sandbox='allow-scripts' src='/sustain'></iframe>");
        // 离开页面就进死循环，worker 照发不误：关浏览器之前怎么也排不空
        String flood = "new Worker(URL.createObjectURL(new Blob([" + quoted("setInterval(() => { for (let i = 0; i < 3; i++) fetch('" + secret
                + "?stuck', {mode: 'no-cors', keepalive: true}).catch(() => 0) }, 15)") + "])));";
        page("/stuck-leaving", "<script>" + flood + "fetch('" + base + "/beacon?stuck', {mode: 'no-cors'});"
                + "for (const e of ['pagehide', 'unload']) addEventListener(e, () => { for (;;); })</script>");
        page("/stuck-leaving-far", "public text<iframe src='" + far + "/stuck-leaving'></iframe><script>" + flood + "</script>");
        page("/stuck", "public text<script>" + flood + "fetch('" + base + "/beacon?stuck', {mode: 'no-cors'});"
                + "setTimeout(() => { for (;;); }, 1500)</script>");
        page("/prerender", "public text<link rel=prerender href='" + secret + "'><script>fetch('/slow')</script>");
        page("/in-many", "<p>public text</p><script>onmessage = e => document.body.append(e.data); fetch('/slow')</script>"
                + ("<iframe src='" + far + "/iso'></iframe><iframe sandbox='allow-scripts' src='/iso'></iframe>").repeat(20));
    }

    /** 写成 JS 字符串；{@code </} 断开，免得提前结束外层的 script。 */
    private static String quoted(String js) {
        return new com.google.gson.Gson().toJson(js);
    }

    @AfterEach
    void stop() throws Exception {
        raw.close();
        sockets.close();
        external.stop(0);
        internal.stop(0);
    }

    private void serveRaw() {
        byte[] body = "<html><body>public text</body></html>".getBytes(StandardCharsets.UTF_8);
        while (!raw.isClosed()) {
            try (java.net.Socket s = raw.accept()) {
                var in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                for (String line = in.readLine(); line != null && !line.isEmpty(); ) line = in.readLine();
                s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\nContent-Length: "
                        + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().write(body);
            } catch (java.io.IOException ignored) {
                // 连接断开或服务关闭
            }
        }
    }

    private void serveWebSockets() {
        while (!sockets.isClosed()) {
            try {
                java.net.Socket s = sockets.accept();
                var in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                String path = String.valueOf(in.readLine());
                String key = "";
                for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                    if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) key = line.substring(18).trim();
                }
                var out = s.getOutputStream();
                if (path.contains("/deny")) {
                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    s.close();
                    continue;
                }
                byte[] sha = java.security.MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                        + java.util.Base64.getEncoder().encodeToString(sha) + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (path.contains("/mute")) {
                    out.write(new byte[]{(byte) 0x83, 0});   // 握手成功，接着是协议不认的帧：连上过，但只报错、不报收到帧
                }
                if (path.contains("/talk")) {
                    byte[] text = "TOP-SECRET".getBytes(StandardCharsets.UTF_8);
                    out.write(new byte[]{(byte) 0x81, (byte) text.length});
                    out.write(text);
                }
                out.flush();   // 不关：连接由浏览器断开
            } catch (Exception ignored) {
                // 连接断开或服务关闭
            }
        }
    }

    private void script(String path, String js) {
        external.createContext(path, ex -> {
            byte[] body = js.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/javascript");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
    }

    private void redirect(String path, String to) {
        external.createContext(path, ex -> {
            ex.getResponseHeaders().add("Location", to);
            ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
    }

    private void page(String path, String html, String... header) {
        external.createContext(path, ex -> {
            if (header.length > 0) ex.getResponseHeaders().add(header[0], header[1]);
            byte[] body = ("<html><body>" + html + "</body></html>").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
    }

    @Test
    @DisplayName("browse_url：跳进内网在启动浏览器之前就被拒，内网一个请求都收不到")
    void browseUrlRefusesARedirectToAnInternalAddress() {
        try (MockedStatic<SsrfGuard> real = mockStatic(SsrfGuard.class, CALLS_REAL_METHODS)) {
            real.when(() -> SsrfGuard.rejectIfBlocked(startsWith(base + "/"))).thenReturn(null);
            for (String path : List.of("/redir", "/two-hops")) {
                String out = new WebTools().browse_url(base + path);
                assertTrue(out.contains("refusing to fetch internal or private address"), out);
            }
        }
        assertEquals(0, internalHits.get());
    }

    @Test
    @DisplayName("提前拒绝只看会不会跳进内网：正常重定向、种 cookie 再跳、转圈都放给浏览器；非 http 目标拒绝")
    void theProbeOnlyRefusesBlockedTargets() {
        // 合法公网地址里的 | { } [ ] 不算 malformed：拿真的 SsrfGuard 口径（URI 解析）走一遍
        Function<String, String> strict = u -> {
            java.net.URI.create(u);
            return guard.apply(u);
        };
        for (String path : List.of("/hop", "/hop#/route", "/cookie-bounce", "/ck1", "/to-plain", "/loop")) {
            assertNull(WebTools.refusalAlongRedirects(client, base + path, strict), path);
        }
        assertTrue(WebTools.fetchWithoutBrowser(client, base + "/to-plain",
                u -> new SsrfGuard.Target(strict.apply(u), List.of(java.net.InetAddress.getLoopbackAddress()))).contains("public text"));
        for (String path : List.of("/redir", "/two-hops", "/to-file")) {
            assertNotNull(WebTools.refusalAlongRedirects(client, base + path, guard), path);
        }
        assertEquals(0, internalHits.get());
    }

    @Test
    @DisplayName("导航后核对：重定向链中间任何一跳、监听到的任何一次导航没过闸都算拒绝")
    void everyNavigationHopIsChecked() {
        Request first = request(base + "/redir", null);
        Request middle = request(secret, first);
        Request last = request(base + "/page", middle);
        Response response = mock(Response.class);
        when(response.url()).thenReturn(base + "/page");
        when(response.request()).thenReturn(last);
        assertNotNull(WebTools.refusalForHops(WebTools.navigationHops(List.of(), response), guard));

        Request clean = request(base + "/page", first);
        when(response.request()).thenReturn(clean);
        assertNull(WebTools.refusalForHops(WebTools.navigationHops(List.of(base + "/page"), response), guard));
        assertNotNull(WebTools.refusalForHops(WebTools.navigationHops(List.of(base + "/page", secret), response), guard));
        assertNotNull(WebTools.refusalForHops(WebTools.navigationHops(List.of(secret), null), guard));
    }

    private static Request request(String url, Request from) {
        Request r = mock(Request.class);
        when(r.url()).thenReturn(url);
        when(r.redirectedFrom()).thenReturn(from);
        return r;
    }

    private Browser launch(Playwright playwright) {
        return launch(playwright, false);
    }

    /** {@code isolated}：去掉产品的那个参数并强制开隔离，让 iframe 真的独立成另一个调试目标。 */
    private Browser launch(Playwright playwright, boolean isolated) {
        // 用产品的启动参数：禁弹窗的那一条也在里面
        BrowserType.LaunchOptions options = WebTools.browserLaunchOptions();
        List<String> args = new ArrayList<>(options.args);
        args.addAll(List.of("--use-mock-keychain", "--password-store=basic"));
        if (isolated) {
            assertTrue(args.remove("--disable-site-isolation-trials"));
            args.add("--site-per-process");
        }
        return playwright.chromium().launch(options.setArgs(args)
                .setExecutablePath(Path.of(System.getProperty("awd.test.chromium"))));
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：唤起 App 的跳转、地址里带 | 的页面照常读到正文")
    void aRealBrowserStillReadsOrdinaryPages() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of(base + "/app-link", pipes + "/plain?a=1|2")) {
                String out = WebTools.renderWithBrowser(browser, path, u -> {
                    java.net.URI.create(u);
                    return guard.apply(u);
                });
                assertTrue(out.contains("public text"), path + " " + out);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：页面脚本经 fetch 重定向、弹窗、service worker 都带不回内网内容")
    void aRealBrowserPageCannotSmuggleInternalContent() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/fetch-redir", "/fetch-far-frame", "/direct-far-frame", "/popup", "/popup-redir", "/worker")) {
                String out = renderAllowingLocalhost(browser, path);
                assertTrue(out.contains("public text") && !out.contains("TOP-SECRET"), path + " " + out);
            }
            assertEquals(0, internalHits.get());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器、产品启动参数：各种会被隔离的 iframe（含嵌套、里面的 worker）直连或经重定向，内网一个请求都收不到")
    void aRealBrowserChecksIsolatedFrames() {
        checkIsolatedFrames(false);
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器、iframe 真的在另一个进程：同上；不经网络加载的那两种挂上时已经在跑，只保证内容不回来")
    void aRealBrowserChecksFramesInOtherProcesses() {
        checkIsolatedFrames(true);
    }

    private void checkIsolatedFrames(boolean isolated) {
        int rounds = Integer.getInteger("awd.test.rounds", 1);
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright, isolated)) {
            for (int round = 0; round < rounds; round++) for (String kind : ISOLATED) {
                String at = kind + " round " + round;
                beacons.clear();
                internalHits.set(0);
                String out = renderAllowingLocalhost(browser, "/in-" + kind);
                assertFalse(out.contains("TOP-SECRET"), at + " " + out);
                if (isolated && RUNS_AT_ONCE.contains(kind) && internalHits.get() > 0) {
                    assertTrue(out.startsWith("Error"), at + " " + out);
                    continue;
                }
                assertEquals(0, internalHits.get(), at);
                assertEquals(java.util.Set.of("frame", "worker", "nested"), beacons, at);
                assertTrue(out.contains("public text"), at + " " + out);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：iframe 发完 keepalive 请求马上被移除，停着的请求也不会漏出去")
    void aRealBrowserChecksFramesThatAreRemoved() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (int wait : QUIT_AFTER) {
                beacons.clear();
                String out = renderAllowingLocalhost(browser, "/in-quit-" + wait);
                assertEquals(0, internalHits.get(), "removed after " + wait);
                assertTrue(beacons.contains("quit") && out.contains("public text"), beacons + " " + out);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：关浏览器那一刻还停着的 keepalive 请求不会被放出去")
    void aRealBrowserReleasesNothingWhenItCloses() throws Exception {
        for (int round = 0; round < Integer.getInteger("awd.test.rounds", 1); round++) {
            for (String path : List.of("/sustain", "/sustain-far", "/sustain-sandbox")) {
                beacons.clear();
                try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
                    String out = renderAllowingLocalhost(browser, path);
                    assertTrue(out.contains("public text"), path + " " + out);
                }
                Thread.sleep(1000);
                assertTrue(beacons.contains("late"), path);
                assertEquals(0, internalHits.get(), path + " round " + round);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：离不开的页面（跨站 iframe 的 pagehide / unload 里死循环、worker 不停发 keepalive）收尾时也不放出请求")
    void aRealBrowserReleasesNothingWhenThePageCannotBeLeft() throws Exception {
        for (int round = 0; round < Integer.getInteger("awd.test.rounds", 1); round++) {
            beacons.clear();
            try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
                String out = renderAllowingLocalhost(browser, "/stuck-leaving-far");
                assertTrue(out.contains("public text"), out);
            }
            Thread.sleep(1000);
            assertTrue(beacons.contains("stuck"));
            assertEquals(0, internalHits.get(), "round " + round);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：页面卡在死循环里，取正文没有超时，到点结束浏览器进程、如实报错，也不放出请求")
    void aRealBrowserThatHangsIsEndedInTime() throws Exception {
        long start = System.nanoTime();
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            String out = assertTimeoutPreemptively(java.time.Duration.ofSeconds(120),
                    () -> WebTools.renderWithBrowser(browser, base + "/stuck", guard));
            assertTrue(out.startsWith("Error browsing URL: the page is too busy"), out);
        }
        assertTrue(System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(90));
        Thread.sleep(1000);
        assertTrue(beacons.contains("stuck"));
        assertEquals(0, internalHits.get());
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：link rel=prerender 指向内网，请求拦不住（Chrome、Edge 会发一个），但整页丢弃")
    void aRealBrowserDropsPagesThatPrerenderAnInternalAddress() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            String out = WebTools.renderWithBrowser(browser, base + "/prerender", guard);
            assertTrue(out.contains("refusing to fetch internal or private address"), out);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：一页 40 个独立 iframe、80 个 worker，内网一个请求都收不到")
    void aRealBrowserChecksManyIsolatedFrames() {
        for (boolean isolated : new boolean[]{false, true}) {
            try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright, isolated)) {
                beacons.clear();
                String out = renderAllowingLocalhost(browser, "/in-many");
                assertEquals(0, internalHits.get());
                assertEquals(java.util.Set.of("frame", "worker", "nested"), beacons);
                assertTrue(out.contains("public text") && !out.contains("TOP-SECRET"), out);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：5000 张图不崩；不停发请求的页面也会返回")
    void aRealBrowserSurvivesBusyPages() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            String out = WebTools.renderWithBrowser(browser, base + "/many", guard);
            assertTrue(out.contains("public text"), out);
            long start = System.nanoTime();
            out = WebTools.renderWithBrowser(browser, base + "/endless", guard);
            // 请求超过一万个时 Playwright 自己会丢掉最早的对象，这时是如实报错
            assertTrue(out.contains("public text") || out.startsWith("Error browsing URL"), out);
            assertTrue(System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(90));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：先种 cookie 再跳转的站点能读到正文（整个 browse_url）")
    void aRealBrowserKeepsCookiesSetOnTheWay() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright);
             MockedStatic<Playwright> created = mockStatic(Playwright.class)) {
            Playwright fake = mock(Playwright.class);
            BrowserType type = mock(BrowserType.class);
            created.when(Playwright::create).thenReturn(fake);
            when(fake.chromium()).thenReturn(type);
            when(type.launch(org.mockito.ArgumentMatchers.any())).thenReturn(browser);
            WebTools tools = new WebTools();
            tools.guard = guard;
            String out = tools.browse_url(base + "/ck1");
            assertTrue(out.contains("public text"), out);
        }
    }

    /** iframe 换到 localhost 是为了跨站（另一个进程），同样算公网。 */
    private String renderAllowingLocalhost(Browser browser, String path) {
        String far = base.replace("127.0.0.1", "localhost") + "/";
        return WebTools.renderWithBrowser(browser, base + path, u -> u.startsWith(far) ? null : guard.apply(u));
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：SharedWorker 与绕过屏蔽的 service worker 建不出来，iframe、弹窗里同步去拿也一样")
    void aRealBrowserHasNoBackgroundWorkers() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/worker-proto", "/shared", "/shared-frame", "/shared-popup", "/shared-srcdoc")) {
                String out = WebTools.renderWithBrowser(browser, base + path, guard);
                assertTrue(out.contains("public text") && !out.contains("TOP-SECRET"), path + " " + out);
            }
            String kinds = WebTools.renderWithBrowser(browser, base + "/shared-types", guard);
            assertTrue(kinds.contains("page:undefined frame:undefined popup:nullnullnull"), kinds);
        }
        assertEquals(0, internalHits.get());
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：普通 Worker 直连或被重定向进内网都拦得下（含 blob、嵌套）")
    void aRealBrowserChecksDedicatedWorkers() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/dedicated-direct", "/dedicated-blob", "/dedicated-nested", "/dedicated-redir", "/dedicated-nested-redir")) {
                String out = WebTools.renderWithBrowser(browser, base + path, guard);
                assertTrue(out.contains("public text") && !out.contains("TOP-SECRET"), path + " " + out);
            }
            assertEquals(0, internalHits.get());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：连上内网的 WebSocket（页面、iframe、worker）丢弃整页；连不上的、公网的不影响")
    void aRealBrowserDropsPagesThatReachedAnInternalWebSocket() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/ws", "/ws-silent", "/ws-mute", "/ws-frame", "/ws-blank-frame", "/ws-far-frame", "/dedicated-ws")) {
                String out = renderAllowingLocalhost(browser, path);
                assertTrue(out.contains("refusing to fetch internal or private address"), path + " " + out);
            }
            // 弹窗能打开时是偶发漏过，多试几次
            for (String path : List.of("/ws-popup", "/ws-link", "/ws-popup", "/ws-link", "/ws-popup", "/ws-link")) {
                String popup = WebTools.renderWithBrowser(browser, base + path, guard);
                assertFalse(popup.contains("TOP-SECRET"), path + " " + popup);
            }
            for (String path : List.of("/ws-denied", "/ws-dead")) {
                String out = WebTools.renderWithBrowser(browser, base + path, guard);
                assertTrue(out.contains("public text socket failed"), path + " " + out);
            }
            String http = ws.replace("ws:", "http:") + "/";
            String open = WebTools.renderWithBrowser(browser, base + "/ws", u -> u.startsWith(http) ? null : guard.apply(u));
            assertTrue(open.contains("public text TOP-SECRET"), open);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：广告、统计请求 302 到连不上的地址，正文照常返回")
    void aRealBrowserKeepsPagesWhoseAdsRedirectNowhere() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            String out = WebTools.renderWithBrowser(browser, base + "/ads", guard);
            assertTrue(out.contains("public text"), out);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器兜底：302 到放开 CORS 的内网服务、且真拿到了响应（放行时闸还没看出来，如 DNS 重绑定），丢弃整页")
    void aRealBrowserDropsPagesThatGotAnInternalResponse() {
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/fetch-redir", "/dedicated-redir")) {
                internalHits.set(0);
                String out = WebTools.renderWithBrowser(browser, base + path,
                        u -> u.equals(secret) && internalHits.get() == 0 ? null : guard.apply(u));
                assertEquals(1, internalHits.get());
                assertTrue(out.contains("refusing to fetch internal or private address"), path + " " + out);
            }
        }
    }

    /** CI 没有浏览器。手动跑：-Dawd.test.chromium=&lt;无头 Chromium 可执行文件&gt;。直接从渲染这一步进，相当于服务器两次回得不一样。 */
    @Test
    @EnabledIfSystemProperty(named = "awd.test.chromium", matches = ".+")
    @DisplayName("真实浏览器：302 与脚本跳转进内网，请求发不出去，正文也不回给模型；子资源照旧拦下")
    void aRealBrowserNeverReturnsInternalContent() {
        List<String> outs = new ArrayList<>();
        try (Playwright playwright = Playwright.create(WebTools.desktopCreateOptions()); Browser browser = launch(playwright)) {
            for (String path : List.of("/redir", "/two-hops", "/script-hop")) {
                outs.add(WebTools.renderWithBrowser(browser, base + path, guard));
            }
            String page = WebTools.renderWithBrowser(browser, base + "/bad-image", guard);
            assertTrue(page.contains("public text"), page);
            assertEquals(0, internalHits.get());
        }
        for (String out : outs) {
            assertTrue(out.contains("refusing to fetch internal or private address"), out);
        }
    }
}

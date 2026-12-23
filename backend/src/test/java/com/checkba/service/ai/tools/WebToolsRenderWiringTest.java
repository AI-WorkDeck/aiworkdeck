// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.SsrfGuard;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.WebSocket;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * renderWithBrowser 的接线，不需要浏览器、CI 上就跑：真浏览器用例（WebToolsRedirectGuardTest）在 CI 是跳过的，
 * 没有这一组，删掉任何一处核对 CI 都还是绿的。闸用真的 SsrfGuard，地址全写成 IP，不依赖 DNS。
 */
class WebToolsRenderWiringTest {

    private static final String PUBLIC = "http://93.184.216.34/page";
    private static final String SECRET = "http://127.0.0.1:9/secret";

    private final Browser browser = mock(Browser.class);
    private final BrowserContext context = mock(BrowserContext.class);
    private final Page page = mock(Page.class);
    private final CDPSession cdp = mock(CDPSession.class);
    private final CDPSession root = mock(CDPSession.class);
    private final Frame main = mock(Frame.class);
    private final Response response = mock(Response.class);
    private Consumer<Request> onRequest = r -> { };
    private Consumer<Response> onResponse = r -> { };
    private Consumer<WebSocket> onWebSocket = w -> { };
    private Consumer<Page> onPage = p -> { };
    private final Map<String, Consumer<JsonObject>> cdpEvents = new HashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        when(browser.newContext(any())).thenReturn(context);
        when(context.newPage()).thenReturn(page);
        when(page.mainFrame()).thenReturn(main);
        doAnswer(i -> onRequest = i.getArgument(0)).when(context).onRequest(any());
        doAnswer(i -> onResponse = i.getArgument(0)).when(context).onResponse(any());
        doAnswer(i -> onWebSocket = i.getArgument(0)).when(page).onWebSocket(any());
        doAnswer(i -> onPage = i.getArgument(0)).when(context).onPage(any());
        when(context.newCDPSession(page)).thenReturn(cdp);
        when(browser.newBrowserCDPSession()).thenReturn(root);
        when(root.send("SystemInfo.getProcessInfo")).thenReturn(processes(null));
        doAnswer(i -> cdpEvents.put(i.getArgument(0), i.getArgument(1))).when(cdp).on(anyString(), any());
        Request nav = navigation(PUBLIC, null);
        when(response.url()).thenReturn(PUBLIC);
        when(response.request()).thenReturn(nav);
        when(response.status()).thenReturn(200);
        when(page.navigate(anyString())).thenReturn(response);
        when(page.content()).thenReturn("<html><body>public text</body></html>");
    }

    /** 内联 mock 的 Answer 引用着测试实例，不清就一直留在测试进程里，两万次调用的参数也跟着留下。 */
    @AfterEach
    void releaseMocks() {
        for (Object m : List.of(browser, context, page, cdp, root, main, response)) framework().clearInlineMock(m);
    }

    /** 浏览器报的进程表；{@code browserPid} 为 null 时只有渲染进程（一个不存在的 pid）。 */
    private static JsonObject processes(Long browserPid) {
        return JsonParser.parseString("{\"processInfo\":[{\"type\":\"renderer\",\"id\":999999999}"
                + (browserPid == null ? "" : ",{\"type\":\"browser\",\"id\":" + browserPid + "}") + "]}").getAsJsonObject();
    }

    private Request request(String url, Request from) {
        Request r = mock(Request.class);
        when(r.url()).thenReturn(url);
        when(r.redirectedFrom()).thenReturn(from);
        return r;
    }

    private Request navigation(String url, Request from) {
        Request r = request(url, from);
        when(r.isNavigationRequest()).thenReturn(true);
        when(r.frame()).thenReturn(main);
        return r;
    }

    /** 弹窗首次导航：frame() 会抛。 */
    private Request popupNavigation(String url, Request from) {
        Request r = request(url, from);
        when(r.isNavigationRequest()).thenReturn(true);
        when(r.frame()).thenThrow(new PlaywrightException("Frame for this navigation request is not available"));
        return r;
    }

    /** 导航成功、取内容之前浏览器又发了这个请求。 */
    private String renderAfter(Request late) {
        return renderAfter(() -> onRequest.accept(late));
    }

    /** 同上，而且拿到了响应。 */
    private String renderAfterResponseTo(Request late) {
        Response answered = mock(Response.class);
        String url = late.url();
        when(answered.url()).thenReturn(url);
        when(answered.request()).thenReturn(late);
        return renderAfter(() -> {
            onRequest.accept(late);
            onResponse.accept(answered);
        });
    }

    private String renderAfter(Runnable events) {
        doAnswer(i -> {
            events.run();
            return "<html><body>public text TOP-SECRET</body></html>";
        }).when(page).content();
        return render();
    }

    private String render() {
        return WebTools.renderWithBrowser(browser, PUBLIC, SsrfGuard::rejectIfBlocked);
    }

    private static void assertRefused(String out) {
        assertTrue(out.contains("refusing to fetch internal or private address"), out);
        assertFalse(out.contains("TOP-SECRET"), out);
    }

    @Test
    @DisplayName("取到内容之后核对：主框架跳进内网、响应链里有内网，都丢弃整页")
    void contentIsDroppedWhenTheMainFrameWentInside() {
        assertRefused(renderAfter(navigation(SECRET, null)));
        Request viaInside = navigation(PUBLIC, request(SECRET, null));
        when(response.request()).thenReturn(viaInside);
        doReturn("<html><body>TOP-SECRET</body></html>").when(page).content();
        assertRefused(render());
    }

    @Test
    @DisplayName("导航失败时核对：跳进内网的失败原因不回给模型")
    void aFailedNavigationInsideDoesNotLeakItsError() {
        when(page.navigate(anyString())).thenAnswer(i -> {
            onRequest.accept(navigation(SECRET, null));
            throw new PlaywrightException("net::ERR_CONNECTION_REFUSED at " + SECRET);
        });
        String out = render();
        assertRefused(out);
        assertFalse(out.contains("ERR_CONNECTION_REFUSED"), out);
    }

    @Test
    @DisplayName("兜底：任何请求（直连或重定向）拿到了内网的响应，都丢弃整页")
    void anInternalResponseDropsThePage() {
        assertRefused(renderAfterResponseTo(request(SECRET, null)));
        assertRefused(renderAfterResponseTo(request(SECRET, request(PUBLIC, null))));
        assertRefused(renderAfterResponseTo(popupNavigation(SECRET, request(PUBLIC, null))));
        assertTrue(renderAfterResponseTo(popupNavigation(PUBLIC, null)).contains("public text"));
        assertTrue(renderAfterResponseTo(request("http://8.8.8.8/x.js", request(PUBLIC, null))).contains("public text"));
    }

    @Test
    @DisplayName("子资源被重定向到不过闸的地址但没拿到响应：带不回内容，正文照常返回；主框架导航仍然严格")
    void aRedirectThatNeverAnsweredDoesNotDropThePage() {
        for (String dead : new String[]{"http://0.0.0.0/ad.js", "http://ads.invalid/ad.js", SECRET}) {
            assertTrue(renderAfter(request(dead, request(PUBLIC, null))).contains("public text"), dead);
        }
        assertRefused(renderAfter(navigation(SECRET, request(PUBLIC, null))));
    }

    @Test
    @DisplayName("link rel=prerender 指向内网：它的请求没有事件，按地址丢弃整页；公网的、以及 preconnect / dns-prefetch / prefetch 不影响")
    void aPrerenderLinkPointingInsideDropsThePage() {
        String body = "<body>public text TOP-SECRET</body>";
        for (String link : new String[]{"<link rel=prerender href='" + SECRET + "'>", "<link rel='next PreRender' href='" + SECRET + "'>",
                "<base href='http://127.0.0.1:9/'><link rel=prerender href='secret'>"}) {
            doReturn("<html><head>" + link + "</head>" + body).when(page).content();
            assertRefused(render());
        }
        for (String link : new String[]{"<link rel=prerender href='/next'>", "<link rel=prerender>", "<link rel=preconnect href='" + SECRET + "'>",
                "<link rel=dns-prefetch href='//ads.invalid'>", "<link rel=prefetch href='" + SECRET + "'>"}) {
            doReturn("<html><head>" + link + "</head>" + body).when(page).content();
            assertTrue(render().contains("public text"), link);
        }
    }

    @Test
    @DisplayName("连上过内网的 WebSocket（收到过帧，或没有失败）丢弃整页；连上之后才出错的也算；握手失败的与公网的不影响")
    void aConnectedInternalWebSocketDropsThePage() {
        for (String url : new String[]{"ws://127.0.0.1:9/feed", "wss://127.0.0.1:9/feed"}) {
            assertRefused(renderAfter(() -> onWebSocket.accept(socket(url, false, false))));
            assertRefused(renderAfter(() -> onWebSocket.accept(socket(url, true, false))));
            assertRefused(renderAfter(() -> onWebSocket.accept(socket(url, true, true))));
            for (String error : new String[]{"Error in connection establishment: net::ERR_CONNECTION_REFUSED", "Forbidden: 403", ": 502",
                    "Error during WebSocket handshake: Unexpected response code: 403",
                    "WebSocket is closed before the connection is established."}) {
                assertTrue(renderAfter(() -> onWebSocket.accept(socket(url, error))).contains("public text"), error);
            }
            // 握手成功、一帧没收到就断：页面已经知道对方在
            for (String error : new String[]{"Unrecognized frame opcode: 3", "Invalid frame header", ""}) {
                assertRefused(renderAfter(() -> onWebSocket.accept(socket(url, error))));
            }
        }
        assertTrue(renderAfter(() -> onWebSocket.accept(socket("wss://93.184.216.34/feed", true, false))).contains("public text"));
    }

    @Test
    @DisplayName("弹窗关掉之前连上的 WebSocket 同样核对")
    void aPopupsWebSocketIsCheckedToo() {
        Page popup = mock(Page.class);
        doAnswer(i -> {
            i.<Consumer<WebSocket>>getArgument(0).accept(socket("ws://127.0.0.1:9/feed", true, false));
            return null;
        }).when(popup).onWebSocket(any());
        assertRefused(renderAfter(() -> onPage.accept(popup)));
        verify(popup).close();
    }

    /** 注册监听时立刻回放：先收到一帧，再出错。 */
    private static WebSocket socket(String url, boolean frame, boolean error) {
        return socket(url, frame, error ? "Error in connection establishment: net::ERR_CONNECTION_REFUSED" : null);
    }

    private static WebSocket socket(String url, String error) {
        return socket(url, false, error);
    }

    private static WebSocket socket(String url, boolean frame, String error) {
        WebSocket ws = mock(WebSocket.class);
        when(ws.url()).thenReturn(url);
        doAnswer(i -> {
            if (frame) i.<Consumer<WebSocketFrame>>getArgument(0).accept(mock(WebSocketFrame.class));
            return null;
        }).when(ws).onFrameReceived(any());
        doAnswer(i -> {
            if (error != null) i.<Consumer<String>>getArgument(0).accept(error);
            return null;
        }).when(ws).onSocketError(any());
        return ws;
    }

    @Test
    @DisplayName("SharedWorker 与 service worker 在打开页面之前就去掉；浏览器启动参数禁止弹窗")
    void backgroundWorkersAndPopupsAreOff() {
        render();
        InOrder order = inOrder(context);
        order.verify(context).addInitScript(WebTools.NO_BACKGROUND_WORKERS);
        order.verify(context).newPage();
        assertTrue(WebTools.NO_BACKGROUND_WORKERS.contains("SharedWorker"));
        assertTrue(WebTools.NO_BACKGROUND_WORKERS.contains("ServiceWorkerContainer.prototype.register"));
        assertTrue(WebTools.browserLaunchOptions().args.contains("--block-new-web-contents"));
        assertTrue(WebTools.browserLaunchOptions().args.contains("--disable-site-isolation-trials"));
        assertTrue(WebTools.browserLaunchOptions().ignoreDefaultArgs.contains("--disable-popup-blocking"));
    }

    @Test
    @DisplayName("唤起 App 的跳转与带 | { } [ ] 的公网地址不影响读正文")
    void appLinksAndUnusualPublicUrlsAreFine() {
        for (String url : new String[]{"weixin://dl/x", "mailto:a@example.com", "http://93.184.216.34/plain?a=1|2",
                "http://93.184.216.34/c?c={type:'bar'}&ids[]=1"}) {
            assertTrue(renderAfter(navigation(url, null)).contains("public text"), url);
        }
    }

    @Test
    @DisplayName("打开页面之前就开始拦：内网请求（含重定向的后续跳）中止，公网（含带 | 的）放行；不用 route；service worker 屏蔽")
    void everyHopIsCheckedBeforeItIsSent() {
        renderAfter(() -> {
            paused("1", SECRET);
            paused("2", "http://93.184.216.34/chart?c=a|b");
        });
        ArgumentCaptor<Browser.NewContextOptions> options = ArgumentCaptor.forClass(Browser.NewContextOptions.class);
        verify(browser).newContext(options.capture());
        assertEquals(ServiceWorkerPolicy.BLOCK, options.getValue().serviceWorkers);
        InOrder order = inOrder(cdp, page);
        order.verify(cdp).send("Fetch.enable");
        order.verify(page).navigate(PUBLIC);
        // 一开 route，Playwright 就会漏报一部分重定向
        verify(context, never()).route(anyString(), any(Consumer.class));
        verify(page, never()).route(anyString(), any(Consumer.class));

        verify(cdp).send(eq("Fetch.failRequest"), argThat(reply -> "1".equals(reply.get("requestId").getAsString())));
        verify(cdp).send(eq("Fetch.continueRequest"), argThat(reply -> "2".equals(reply.get("requestId").getAsString())));
    }

    @Test
    @DisplayName("请求已经撤销时放行会报错，不影响页面")
    void aRequestThatIsAlreadyGoneIsIgnored() {
        when(cdp.send(eq("Fetch.continueRequest"), any())).thenThrow(new PlaywrightException("Invalid InterceptionId"));
        assertTrue(renderAfter(() -> paused("1", PUBLIC)).contains("public text"));
    }

    private void paused(String id, String url) {
        cdpEvents.get("Fetch.requestPaused").accept(pausedEvent(id, url));
    }

    private static JsonObject pausedEvent(String id, String url) {
        JsonObject request = new JsonObject();
        request.addProperty("url", url);
        JsonObject event = new JsonObject();
        event.addProperty("requestId", id);
        event.add("request", request);
        return event;
    }

    @Test
    @DisplayName("弹窗一出现就关，关不掉也不影响主页面；主页面自己不关")
    void popupsAreClosed() {
        Page popup = mock(Page.class);
        doThrow(new PlaywrightException("already closed")).when(popup).close();
        when(page.content()).thenAnswer(i -> {
            onPage.accept(popup);
            onPage.accept(page);
            return "<html><body>public text</body></html>";
        });
        assertTrue(render().contains("public text"));
        verify(popup).close();
        verify(page, never()).close();
    }

    // ---- 独立进程的 iframe：子目标的消息包在 sendMessageToTarget / receivedMessageFromTarget 里 ----

    /** 发给子目标的命令，「会话 方法」，嵌套的写成「S1/S2 方法」。 */
    private final List<String> toChildren = new ArrayList<>();
    private final Map<String, JsonObject> lastParams = new HashMap<>();

    /** 浏览器这一侧：记下发给子目标的命令，{@code fails} 命中的回错误，其余回成功。 */
    private void childrenAnswer(String fails) {
        when(cdp.send(eq("Target.sendMessageToTarget"), any())).thenAnswer(i -> {
            deliver("", i.getArgument(1), fails);
            return new JsonObject();
        });
    }

    private void deliver(String above, JsonObject wrapped, String fails) {
        String session = above + wrapped.get("sessionId").getAsString();
        JsonObject command = JsonParser.parseString(wrapped.get("message").getAsString()).getAsJsonObject();
        String method = command.get("method").getAsString();
        if (method.equals("Target.sendMessageToTarget")) {
            deliver(session + "/", command.getAsJsonObject("params"), fails);
        } else {
            toChildren.add(session + " " + method);
            lastParams.put(session + " " + method, command.getAsJsonObject("params"));
        }
        JsonObject reply = new JsonObject();
        reply.add("id", command.get("id"));
        reply.add(method.equals(fails) ? "error" : "result", new JsonObject());
        fromChild(session, reply);
    }

    private void fromChild(String session, JsonObject message) {
        int cut = session.lastIndexOf('/');
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", session.substring(cut + 1));
        params.addProperty("message", message.toString());
        eventOn(cut < 0 ? "" : session.substring(0, cut), "Target.receivedMessageFromTarget", params);
    }

    /** 在页面（""）或某个子目标上触发一个事件。 */
    private void eventOn(String session, String method, JsonObject params) {
        if (session.isEmpty()) {
            cdpEvents.get(method).accept(params);
            return;
        }
        JsonObject message = new JsonObject();
        message.addProperty("method", method);
        message.add("params", params);
        fromChild(session, message);
    }

    private static JsonObject session(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("sessionId", id);
        o.addProperty("waitingForDebugger", true);
        return o;
    }

    @Test
    @DisplayName("独立进程的 iframe 逐层挂上：先开拦截、再管下一层，最后才放它跑；里面的请求走同一道闸")
    void isolatedFramesAreGatedBeforeTheyRun() {
        childrenAnswer(null);
        String out = renderAfter(() -> {
            eventOn("", "Target.attachedToTarget", session("S1"));
            eventOn("S1", "Target.attachedToTarget", session("S2"));
            for (String at : List.of("S1", "S1/S2")) {
                eventOn(at, "Fetch.requestPaused", pausedEvent("bad", SECRET));
                assertEquals("bad", lastParams.get(at + " Fetch.failRequest").get("requestId").getAsString());
                eventOn(at, "Fetch.requestPaused", pausedEvent("good", PUBLIC));
                assertEquals("good", lastParams.get(at + " Fetch.continueRequest").get("requestId").getAsString());
            }
        });
        assertTrue(out.contains("public text"), out);
        List<String> expected = new ArrayList<>();
        for (String at : List.of("S1", "S1/S2")) {
            for (String m : List.of("Fetch.enable", "Target.setAutoAttach", "Runtime.runIfWaitingForDebugger")) expected.add(at + " " + m);
        }
        for (String at : List.of("S1", "S1/S2")) {
            for (String m : List.of("Fetch.failRequest", "Fetch.continueRequest")) expected.add(at + " " + m);
        }
        assertEquals(expected, toChildren);

        ArgumentCaptor<JsonObject> onPage = ArgumentCaptor.forClass(JsonObject.class);
        InOrder order = inOrder(cdp, page);
        order.verify(cdp).send(eq("Target.setAutoAttach"), onPage.capture());
        order.verify(page).navigate(PUBLIC);
        for (JsonObject p : List.of(onPage.getValue(), lastParams.get("S1 Target.setAutoAttach"))) {
            assertTrue(p.get("autoAttach").getAsBoolean() && p.get("waitForDebuggerOnStart").getAsBoolean() && !p.get("flatten").getAsBoolean());
            assertEquals("[{\"type\":\"iframe\"}]", p.get("filter").toString());
        }
    }

    @Test
    @DisplayName("iframe 没管起来：一直停着不放行，整页丢弃；它已经消失的不算")
    void anIsolatedFrameThatCannotBeGatedStaysPaused() {
        for (String step : List.of("Fetch.enable", "Target.setAutoAttach")) {
            toChildren.clear();
            childrenAnswer(step);
            assertIncomplete(renderAfter(() -> eventOn("", "Target.attachedToTarget", session("S1"))));
            assertFalse(toChildren.contains("S1 Runtime.runIfWaitingForDebugger"), step);
            assertTrue(renderAfter(() -> {
                eventOn("", "Target.attachedToTarget", session("S1"));
                eventOn("", "Target.detachedFromTarget", session("S1"));
            }).contains("public text"), step);
        }
        // 命令根本发不出去
        doThrow(new PlaywrightException("No session with given id")).when(cdp).send(eq("Target.sendMessageToTarget"), any());
        assertIncomplete(renderAfter(() -> eventOn("", "Target.attachedToTarget", session("S1"))));
    }

    @Test
    @DisplayName("挂上时已经在跑的 iframe：之前发过什么不知道，整页丢弃，它消失了也一样；之后的请求照样过闸")
    void anIsolatedFrameThatWasNotHeldDropsThePage() {
        childrenAnswer(null);
        JsonObject running = session("S1");
        running.addProperty("waitingForDebugger", false);
        assertIncomplete(renderAfter(() -> {
            eventOn("", "Target.attachedToTarget", running);
            eventOn("S1", "Fetch.requestPaused", pausedEvent("bad", SECRET));
            eventOn("", "Target.detachedFromTarget", session("S1"));
        }));
        assertTrue(toChildren.contains("S1 Fetch.failRequest"));
    }

    @Test
    @DisplayName("看不懂的事件：整页丢弃")
    void anUnreadableEventDropsThePage() {
        childrenAnswer(null);
        JsonObject garbage = session("S1");
        garbage.addProperty("message", "not json {");
        assertIncomplete(renderAfter(() -> {
            eventOn("", "Target.attachedToTarget", session("S1"));
            eventOn("", "Target.receivedMessageFromTarget", garbage);
        }));
        assertIncomplete(renderAfter(() -> eventOn("", "Fetch.requestPaused", new JsonObject())));
    }

    private static void assertIncomplete(String out) {
        assertTrue(out.contains("could not check every request"), out);
        assertFalse(out.contains("TOP-SECRET"), out);
    }

    @Test
    @DisplayName("答复一个请求时又来下一个：两万个连着来也不套娃；栈真用光了也只是工具报错")
    void aBurstOfRequestsDoesNotOverflowTheStack() {
        AtomicInteger sent = new AtomicInteger();
        when(cdp.send(eq("Fetch.continueRequest"), any())).thenAnswer(i -> {
            if (sent.incrementAndGet() < 20_000) paused("n" + sent.get(), PUBLIC);
            return new JsonObject();
        });
        assertTrue(renderAfter(() -> paused("n0", PUBLIC)).contains("public text"));
        assertEquals(20_000, sent.get());

        when(page.navigate(anyString())).thenThrow(new StackOverflowError());
        assertTrue(render().startsWith("Error browsing URL: the page is too busy"));
    }

    @Test
    @DisplayName("请求没完没了：过了时限就不再答复，不会一直排不空")
    void anEndlessStreamOfRequestsIsCutOff() {
        BrowserRequestGate.install(cdp, SsrfGuard::rejectIfBlocked, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200));
        when(cdp.send(eq("Fetch.continueRequest"), any())).thenAnswer(i -> {
            paused("again", PUBLIC);
            return new JsonObject();
        });
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () -> paused("first", PUBLIC));
    }

    @Test
    @DisplayName("过了时限还有事件没处理：看不全页面发了什么，内容不能用")
    void eventsLeftOverAfterTheTimeLimitDropThePage() {
        BrowserRequestGate gate = BrowserRequestGate.install(cdp, SsrfGuard::rejectIfBlocked, 0);
        assertFalse(gate.incomplete());
        paused("late", SECRET);
        assertTrue(gate.incomplete());
        verify(cdp, never()).send(eq("Fetch.continueRequest"), any());
    }

    @Test
    @DisplayName("守卫卡在 DNS 里：最多等到时限，按拒绝算，内容不能用；不会把调用方一起卡住")
    void aGuardThatHangsIsARefusal() {
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        BrowserRequestGate gate = BrowserRequestGate.install(cdp, u -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200));
        try {
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () -> {
                paused("1", PUBLIC);
                assertNotNull(gate.check(PUBLIC));
            });
            assertTrue(gate.incomplete());
            verify(cdp).send(eq("Fetch.failRequest"), argThat(reply -> "1".equals(reply.get("requestId").getAsString())));
            verify(cdp, never()).send(eq("Fetch.continueRequest"), any());
        } finally {
            never.countDown();
        }
    }

    @Test
    @DisplayName("守卫自己抛异常：请求不放行，整页丢弃")
    void aGuardThatThrowsNeverLetsARequestThrough() {
        doAnswer(i -> {
            paused("1", "http://8.8.8.8/x.js");
            return "<html><body>public text TOP-SECRET</body></html>";
        }).when(page).content();
        assertIncomplete(WebTools.renderWithBrowser(browser, PUBLIC, u -> {
            if (u.contains("8.8.8.8")) throw new IllegalStateException("resolver broke");
            return null;
        }));
        verify(cdp, never()).send(eq("Fetch.continueRequest"), any());
    }

    @Test
    @DisplayName("browse_url 让浏览器从原始地址打开：途中种的 cookie 由浏览器自己拿到")
    void theBrowserStartsFromTheOriginalAddress() throws Exception {
        com.sun.net.httpserver.HttpServer site = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        site.createContext("/", ex -> {
            boolean first = ex.getRequestURI().getPath().equals("/ck1");
            if (first) ex.getResponseHeaders().add("Location", "/ck2");
            ex.sendResponseHeaders(first ? 302 : 200, -1);
            ex.close();
        });
        site.start();
        String start = "http://127.0.0.1:" + site.getAddress().getPort() + "/ck1";
        try (MockedStatic<Playwright> created = mockStatic(Playwright.class);
             MockedStatic<SsrfGuard> open = mockStatic(SsrfGuard.class, CALLS_REAL_METHODS)) {
            open.when(() -> SsrfGuard.rejectIfBlocked(anyString())).thenReturn(null);
            Playwright playwright = mock(Playwright.class);
            BrowserType type = mock(BrowserType.class);
            created.when(Playwright::create).thenReturn(playwright);
            when(playwright.chromium()).thenReturn(type);
            when(type.launch(any())).thenReturn(browser);
            assertTrue(new WebTools().browse_url(start).contains("public text"));
        } finally {
            site.stop(0);
        }
        verify(page).navigate(start);
    }

    @Test
    @DisplayName("交还浏览器之前先离开这一页，还停着的请求（公网的也）全部中止：会话一断，新版 Chrome 会把 keepalive 请求放出去")
    void requestsStillPausedAtTheEndAreAborted() {
        childrenAnswer(null);
        when(page.navigate(eq("about:blank"), any())).thenAnswer(i -> {
            paused("page", PUBLIC);
            eventOn("S1", "Fetch.requestPaused", pausedEvent("frame", SECRET));
            return null;
        });
        assertTrue(renderAfter(() -> eventOn("", "Target.attachedToTarget", session("S1"))).contains("public text"));
        verify(cdp).send(eq("Fetch.failRequest"), argThat(reply -> "page".equals(reply.get("requestId").getAsString())));
        assertEquals("frame", lastParams.get("S1 Fetch.failRequest").get("requestId").getAsString());
        InOrder order = inOrder(page);
        order.verify(page).content();
        order.verify(page).navigate(eq("about:blank"), any());
        order.verify(page, atLeastOnce()).waitForTimeout(anyDouble());

        // 离开页面之后才到的，也要等到没有动静为止
        AtomicInteger late = new AtomicInteger();
        doAnswer(i -> {
            if (late.incrementAndGet() <= 3) paused("late" + late.get(), PUBLIC);
            return null;
        }).when(page).waitForTimeout(anyDouble());
        assertTrue(render().contains("public text"));
        for (String id : List.of("late1", "late2", "late3")) {
            verify(cdp).send(eq("Fetch.failRequest"), argThat(reply -> id.equals(reply.get("requestId").getAsString())));
        }
        assertEquals(4, late.get());

        // 收尾出错不影响已经拿到的结果
        when(page.navigate(eq("about:blank"), any())).thenThrow(new PlaywrightException("closed"));
        assertTrue(render().contains("public text"));
    }

    @Test
    @DisplayName("离不开的页面：直接结束浏览器进程，不照常关（那会把停着的请求放出去）；离得开的不动它")
    void aPageThatCannotBeLeftEndsTheBrowserProcess() throws Exception {
        Process stand = new ProcessBuilder("sleep", "60").start();
        try {
            when(root.send("SystemInfo.getProcessInfo")).thenReturn(processes(stand.pid()));
            assertTrue(render().contains("public text"));
            assertTrue(stand.isAlive());
            when(page.navigate(eq("about:blank"), any())).thenThrow(new PlaywrightException("Timeout 10000ms exceeded"));
            assertTrue(render().contains("public text"));
            assertTrue(stand.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            stand.destroyForcibly();
        }
    }
}

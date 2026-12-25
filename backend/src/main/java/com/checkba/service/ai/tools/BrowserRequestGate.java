// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 页面发起的每个请求、重定向的每一跳都先过闸，不过的当场中止、不会发出去。
 *
 * <p>刻意不用 {@code route()}：它只对第一跳调用；更糟的是 Playwright 1.43 一开 route，就会把新版 Chromium 的一部分
 * 重定向当成「同一请求重发」直接放行，后一跳连 request/response 事件都没有（真实浏览器带负载实测漏过 2%–12%），
 * 事后核对也就看不见。不用 route，事件是全的。
 *
 * <p>独立进程里的 iframe（跨站、sandbox、Origin-Agent-Cluster 等）是另一个调试目标，页面会话的 {@code Fetch} 管不到，
 * {@code --disable-site-isolation-trials} 能把它们留在页面会话里，但浏览器不保证一直认这个参数。所以另外逐层挂上：子目标先停住，
 * 等 {@code Fetch.enable} 与下一层的自动挂载都确认成功才放它跑；中途失败就让它一直停着，并丢弃整页。
 * 用的是已弃用的 {@code flatten:false}（消息包在 sendMessageToTarget / receivedMessageFromTarget 里）：
 * flatten 模式下子会话的消息带自己的 sessionId，而 Playwright 的 CDPSession 不暴露子会话，收发都做不到。
 */
final class BrowserRequestGate {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BrowserRequestGate.class);

    /** 比「导航 30 秒 + 等空闲 20 秒」略长。到点不再答复，请求就一直停着：不停发请求的页面不能把调用方耗死在排空队列里。 */
    static final long BUDGET_NANOS = TimeUnit.SECONDS.toNanos(60);

    private static final long SHUT_DOWN_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int QUIET_MILLIS = 100;
    /** 一页能连着发几万个，日志只记前面的。 */
    private static final int MAX_LOGGED_REFUSALS = 20;

    static final String UNCHECKED = "Error browsing URL: could not check every request this page made. The page was NOT loaded — do not treat this as empty content.";

    private static final Runnable NOTHING = () -> { };

    /** 一个调试目标。页面自己没有 parent。 */
    private static final class Target {
        final Target parent;
        final String sessionId;
        final Map<Integer, Pending> pending = new HashMap<>();
        int lastId;

        Target(Target parent, String sessionId) {
            this.parent = parent;
            this.sessionId = sessionId;
        }
    }

    private record Pending(Runnable then, Consumer<String> onError) {}

    private final CDPSession cdp;
    private final Function<String, String> guard;
    /** 一页一个线程，空闲一秒自己退出。卡在解析里的叫不停，只能不等它。 */
    private final ExecutorService lookups = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "browse-url-guard");
        t.setDaemon(true);
        return t;
    });
    private long deadline;
    private final Map<String, Target> children = new HashMap<>();
    /** 没能管起来、也还没消失的子目标。 */
    private final Set<String> unmanaged = new HashSet<>();
    private final Queue<Runnable> queue = new ArrayDeque<>();
    private boolean draining;
    private boolean broken;
    private boolean closing;
    private int handled;
    private int refusals;

    private BrowserRequestGate(CDPSession cdp, Function<String, String> guard, long budgetNanos) {
        this.cdp = cdp;
        this.guard = guard;
        this.deadline = System.nanoTime() + budgetNanos;
    }

    /** 在打开任何地址之前调用。 */
    static BrowserRequestGate install(CDPSession cdp, Function<String, String> guard, long budgetNanos) {
        BrowserRequestGate gate = new BrowserRequestGate(cdp, guard, budgetNanos);
        Target page = new Target(null, null);
        for (String event : List.of("Fetch.requestPaused", "Target.attachedToTarget",
                "Target.receivedMessageFromTarget", "Target.detachedFromTarget")) {
            cdp.on(event, params -> gate.submit(() -> gate.handle(page, event, params)));
        }
        cdp.send("Fetch.enable");
        cdp.send("Target.setAutoAttach", autoAttach());
        return gate;
    }

    /**
     * 关浏览器之前调用。调试会话一断，新版 Chrome 会把还停着的 keepalive 请求放出去（实测），所以先离开这一页、
     * 不再有新请求，再把停着的全部中止，直到没有动静。独立进程里的 iframe 做不到：离开页面它的会话就断了。
     *
     * @return 是否真的没有动静了；返回 false 或抛出时还可能有请求停着，不能照常关浏览器
     */
    boolean shutDown(Page page) {
        closing = true;
        deadline = System.nanoTime() + SHUT_DOWN_NANOS;
        submit(NOTHING);
        page.navigate("about:blank", new Page.NavigateOptions().setTimeout(TimeUnit.NANOSECONDS.toMillis(SHUT_DOWN_NANOS)));
        int before;
        do {
            before = handled;
            page.waitForTimeout(QUIET_MILLIS);
        } while (handled != before && System.nanoTime() - deadline < 0);
        return handled == before && queue.isEmpty();
    }

    /** 有事件没处理成（含到点还排着队的）、或有子目标没管起来：看不全页面发了什么，内容不能用。 */
    boolean incomplete() {
        return broken || !unmanaged.isEmpty() || !queue.isEmpty();
    }

    /** 过守卫。守卫要查 DNS，系统解析器没有期限，所以最多等到这一页的时限；到点按拒绝算，整页丢弃。 */
    String check(String url) {
        Future<String> answer = lookups.submit(() -> guard.apply(url));
        try {
            return answer.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            log.warn("browse_url: ran out of time checking {}, the page will be discarded", LogSafe.chars(url));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException("could not check " + url, e.getCause());
        }
        broken = true;
        return UNCHECKED;
    }

    private static JsonObject autoAttach() {
        JsonObject iframe = new JsonObject();
        iframe.addProperty("type", "iframe");
        JsonArray filter = new JsonArray();
        filter.add(iframe);
        JsonObject params = new JsonObject();
        params.addProperty("autoAttach", true);
        params.addProperty("waitForDebuggerOnStart", true);
        params.addProperty("flatten", false);
        params.add("filter", filter);
        return params;
    }

    /**
     * 事件回调里只入队，由最外层那次调用排空：{@code cdp.send} 会阻塞并就地派发后面的事件，
     * 在回调里直接处理会一层套一层，几千个请求就 StackOverflowError。
     */
    private void submit(Runnable task) {
        queue.add(task);
        if (draining) return;
        draining = true;
        try {
            while (System.nanoTime() - deadline < 0) {
                Runnable next = queue.poll();
                if (next == null) return;
                handled++;
                try {
                    next.run();
                } catch (RuntimeException e) {
                    broken = true;
                    log.warn("browse_url: could not process a browser event, the page will be discarded", e);
                }
            }
        } finally {
            draining = false;
        }
    }

    private void handle(Target target, String event, JsonObject params) {
        switch (event) {
            case "Fetch.requestPaused" -> decide(target, params);
            case "Target.attachedToTarget" -> attach(target, params.get("sessionId").getAsString(), params.get("waitingForDebugger").getAsBoolean());
            case "Target.detachedFromTarget" -> forget(params.get("sessionId").getAsString());
            case "Target.receivedMessageFromTarget" -> {
                Target child = children.get(params.get("sessionId").getAsString());
                if (child != null) receive(child, JsonParser.parseString(params.get("message").getAsString()).getAsJsonObject());
            }
            default -> { }
        }
    }

    private void receive(Target child, JsonObject message) {
        if (!message.has("id")) {
            handle(child, message.get("method").getAsString(), message.getAsJsonObject("params"));
            return;
        }
        Pending reply = child.pending.remove(message.get("id").getAsInt());
        if (reply == null) return;
        if (message.has("error")) {
            reply.onError().accept(message.get("error").toString());
        } else {
            reply.then().run();
        }
    }

    private void decide(Target target, JsonObject event) {
        String url = event.getAsJsonObject("request").get("url").getAsString();
        JsonObject reply = new JsonObject();
        reply.add("requestId", event.get("requestId"));
        boolean refused = closing || check(com.checkba.util.SsrfGuard.normalize(url)) != null;
        if (refused) {
            if (refusals++ < MAX_LOGGED_REFUSALS) log.warn("browse_url aborted a request to a blocked target: {}", LogSafe.chars(url));
            reply.addProperty("errorReason", "BlockedByClient");
        }
        // 答复送不到时请求仍然停着，不会发出去；多半是它自己已经撤销了
        send(target, refused ? "Fetch.failRequest" : "Fetch.continueRequest", reply, NOTHING,
                error -> log.debug("browse_url: request already gone: {}", LogSafe.chars(error)));
    }

    /**
     * {@code held} 为假：挂上时它已经在跑，之前发过什么无从知道，内容作废。不经网络加载的独立 iframe
     * （sandbox 的 srcdoc、data:）就是这样，只有 {@code --disable-site-isolation-trials} 能让它们不独立出去，所以那个参数要留着。
     */
    private void attach(Target parent, String sessionId, boolean held) {
        if (!held) broken = true;
        Target child = new Target(parent, sessionId);
        children.put(sessionId, child);
        Consumer<String> failed = error -> {
            log.warn("browse_url: could not take control of an iframe: {}", LogSafe.chars(error));
            if (children.containsKey(sessionId)) unmanaged.add(sessionId);
        };
        send(child, "Fetch.enable", new JsonObject(),
                () -> send(child, "Target.setAutoAttach", autoAttach(),
                        () -> send(child, "Runtime.runIfWaitingForDebugger", new JsonObject(), NOTHING, failed), failed), failed);
    }

    /** 上层消失时下层不一定再单独通知。 */
    private void forget(String sessionId) {
        children.remove(sessionId);
        unmanaged.remove(sessionId);
        List<String> below = children.values().stream()
                .filter(t -> sessionId.equals(t.parent.sessionId)).map(t -> t.sessionId).toList();
        below.forEach(this::forget);
    }

    private void send(Target target, String method, JsonObject params, Runnable then, Consumer<String> onError) {
        if (target.parent == null) {
            try {
                cdp.send(method, params);
            } catch (PlaywrightException e) {
                onError.accept(e.getMessage());
                return;
            }
            then.run();
            return;
        }
        int id = ++target.lastId;
        target.pending.put(id, new Pending(then, onError));
        JsonObject message = new JsonObject();
        message.addProperty("id", id);
        message.addProperty("method", method);
        message.add("params", params);
        JsonObject wrapped = new JsonObject();
        wrapped.addProperty("sessionId", target.sessionId);
        wrapped.addProperty("message", message.toString());
        send(target.parent, "Target.sendMessageToTarget", wrapped, NOTHING, onError);
    }
}

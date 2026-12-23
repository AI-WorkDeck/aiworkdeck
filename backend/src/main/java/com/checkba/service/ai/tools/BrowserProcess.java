// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.PlaywrightException;

import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 从外面结束浏览器进程，给两种正常办法收不了场的页面用：{@code page.content()} 没有超时，页面卡在死循环里就一直等，
 * 而 Playwright 的对象不能跨线程调用；离不开的页面若照常关浏览器，还停着的 keepalive 请求会被放出去，直接杀掉就不会。
 */
final class BrowserProcess {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BrowserProcess.class);

    private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "browse-url-watchdog");
        t.setDaemon(true);
        return t;
    });

    static {
        WATCHDOG.setRemoveOnCancelPolicy(true);
    }

    private final Optional<ProcessHandle> process;
    private volatile boolean killed;

    private BrowserProcess(Optional<ProcessHandle> process) {
        this.process = process;
    }

    /** 在打开任何地址之前调用。 */
    static BrowserProcess of(Browser browser) {
        try {
            CDPSession session = browser.newBrowserCDPSession();
            for (var each : session.send("SystemInfo.getProcessInfo").getAsJsonArray("processInfo")) {
                var info = each.getAsJsonObject();
                if ("browser".equals(info.get("type").getAsString())) {
                    return new BrowserProcess(ProcessHandle.of(info.get("id").getAsLong()));
                }
            }
        } catch (PlaywrightException e) {
            log.warn("browse_url: could not look up the browser process: {}", e.getMessage());
        }
        return new BrowserProcess(Optional.empty());
    }

    ScheduledFuture<?> killAfter(long nanos) {
        return WATCHDOG.schedule(this::kill, nanos, TimeUnit.NANOSECONDS);
    }

    void kill() {
        if (killed) return;
        killed = true;
        log.warn("browse_url: ending the browser process, the page does not respond (known process: {})", process.isPresent());
        process.ifPresent(ProcessHandle::destroyForcibly);
    }

    boolean killed() {
        return killed;
    }
}

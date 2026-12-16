// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/** Private parent/child launch readiness; this is not per-connection server authentication. */
@Component
public final class BackendBindReady implements ApplicationListener<WebServerInitializedEvent> {
    @Override public void onApplicationEvent(WebServerInitializedEvent event) {
        notifyBound(event.getWebServer().getPort());
    }

    public static void notifyBound(int actualPort) {
        String message = message(actualPort, System.getenv("AWD_BACKEND_PUBLIC_PORT"),
                System.getenv("AWD_BACKEND_LAUNCH_ID"), ProcessHandle.current().pid());
        if (message != null) {
            // stdout is the child pipe owned by the shell. Never include either bearer credential.
            System.out.println(message);
            System.out.flush();
        }
    }

    static String message(int actualPort, String expectedPort, String generation, long pid) {
        if (generation == null || !generation.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
                || actualPort < 1 || actualPort > 65535 || pid < 1
                || !Integer.toString(actualPort).equals(expectedPort)) return null;
        return "AWD_BACKEND_BOUND " + generation + " " + pid + " " + actualPort;
    }
}

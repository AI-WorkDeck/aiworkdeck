// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/**
 * A proxy given to Maven itself ({@code -Dhttps.proxyHost}, for its downloads) is handed on to the tests and wins over
 * argLine. A proxy looks names up on its own, so the tests could reach other computers through it: taken out before
 * the first test.
 */
public class NoProxyInTests implements LauncherSessionListener {
    @Override
    public void launcherSessionOpened(LauncherSession session) {
        for (String name : new String[]{"http.proxyHost", "https.proxyHost", "ftp.proxyHost", "socksProxyHost"}) System.clearProperty(name);
    }
}

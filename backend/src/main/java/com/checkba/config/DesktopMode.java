// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Whether this is the desktop app, where one person uses the instance. security.local-mode alone does not say so: it can be
 * set on a server by mistake. As in LocalCoreBootstrap it takes the desktop profile too; anything missing, unreadable or
 * contradicting counts as a server.
 */
public final class DesktopMode {

    private static final Profiles SERVER = Profiles.of("prod", "cloud", "case", "ops", "dev");

    private DesktopMode() { }

    public static boolean isDesktop(Environment environment) {
        if (environment == null || !environment.acceptsProfiles(Profiles.of("desktop")) || environment.acceptsProfiles(SERVER)) return false;
        try {
            return environment.getProperty("security.local-mode", Boolean.class, false);
        } catch (IllegalArgumentException | ConversionException unreadable) {
            return false;
        }
    }
}

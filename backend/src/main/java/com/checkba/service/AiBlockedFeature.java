// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Whether lawyers can mark files 「不给 AI 看」 (dev-board#2801): {@code files.ai-blocked.enabled}, env
 * {@code AWD_AI_BLOCKED_ENABLED}, off by default. Off, no new mark can be set and no text names the feature; marks that
 * exist, recovery material and mapping lists still keep files from the AI. Static so that the static helpers of
 * {@link ProjectFileAccessService} can ask; before startup it reads the system property of the same name (the test JVM sets it).
 */
@Component
public class AiBlockedFeature {
    private static volatile boolean enabled = Boolean.getBoolean("files.ai-blocked.enabled");

    public AiBlockedFeature(@Value("${files.ai-blocked.enabled:false}") boolean enabled) {
        AiBlockedFeature.enabled = enabled;
    }

    public static boolean on() {
        return enabled;
    }

    /** For tests; returns the value before, to put back. */
    public static boolean set(boolean on) {
        boolean before = enabled;
        enabled = on;
        return before;
    }
}

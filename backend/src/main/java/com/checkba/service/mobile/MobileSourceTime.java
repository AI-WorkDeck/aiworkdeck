// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import java.time.Duration;
import java.time.Instant;

/**
 * dev-board#3198: when the desktop read what it sends, so that a request arriving late cannot replace a newer one.
 * Only times a request can still be on its way for are compared. A desktop clock that is hours wrong, or was just set
 * back, must not make the cloud refuse everything that follows; such requests are taken in order of arrival.
 */
final class MobileSourceTime {
    private static final Duration AHEAD = Duration.ofMinutes(5);
    /** Reading and uploading one large file: the desktop itself gives up on an upload after 10 minutes. */
    private static final Duration BEHIND = Duration.ofMinutes(30);

    private MobileSourceTime() {}

    /** @return milliseconds, or null if this time cannot be used for ordering (also for older desktops, which send none) */
    static Long comparable(Instant source) {
        if (source == null) return null;
        Instant now = Instant.now();
        return source.isAfter(now.plus(AHEAD)) || source.isBefore(now.minus(BEHIND)) ? null : source.toEpochMilli();
    }

    static boolean isOlder(Long source, Long stored) { return source != null && stored != null && source < stored; }

    static void requireNotOlder(Long source, Long stored) {
        if (isOlder(source, stored)) throw new OlderSourceException(stored);
    }
}

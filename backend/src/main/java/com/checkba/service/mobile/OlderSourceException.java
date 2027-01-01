// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.service.LangText;

/**
 * dev-board#3198: the request was read before what the cloud already has, so nothing was changed. Never answered as a
 * success: a desktop whose clock was just corrected must learn that its newer content is not stored, and with
 * {@code newestSourceAt} it can send it again at once. A request that merely arrived late has nobody left to do that.
 */
public class OlderSourceException extends IllegalArgumentException {
    public static final String REASON = "OLDER_SOURCE";
    private final long newestSourceAt;

    public OlderSourceException(long newestSourceAt) {
        super(LangText.of("云端已有更新的内容，这次未更改", "The cloud already has newer content; nothing was changed"));
        this.newestSourceAt = newestSourceAt;
    }

    /** Milliseconds, on the clock of the desktop that sent it. */
    public long getNewestSourceAt() { return newestSourceAt; }
}

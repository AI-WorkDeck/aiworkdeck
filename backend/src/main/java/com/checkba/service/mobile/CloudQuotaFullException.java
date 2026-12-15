// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

/**
 * dev-board#2240: the subscription's cloud backup space is full. GlobalExceptionHandler answers
 * {@code code=1, reason=QUOTA_FULL, usedBytes, quotaBytes} so clients branch on the reason, not the
 * (localized) text. Still an IllegalArgumentException, so existing callers keep refusing the write.
 */
public class CloudQuotaFullException extends IllegalArgumentException {
    public static final String REASON = "QUOTA_FULL";
    private final long usedBytes;
    private final long quotaBytes;

    public CloudQuotaFullException(String message, long usedBytes, long quotaBytes) {
        super(message);
        this.usedBytes = usedBytes;
        this.quotaBytes = quotaBytes;
    }

    public long getUsedBytes() { return usedBytes; }

    public long getQuotaBytes() { return quotaBytes; }
}

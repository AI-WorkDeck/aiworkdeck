// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

/**
 * The account has no cloud storage at all (no active subscription), as opposed to
 * {@link CloudQuotaFullException}, a plan whose space is used up. The message stays the general
 * storageLimit text; callers that can say something more useful branch on the type, HTTP clients on
 * {@code reason=NO_CLOUD_SPACE}. Still an IllegalArgumentException, so existing callers keep refusing the write.
 */
public class CloudNoSpaceException extends IllegalArgumentException {
    public static final String REASON = "NO_CLOUD_SPACE";

    public CloudNoSpaceException(String message) { super(message); }
}

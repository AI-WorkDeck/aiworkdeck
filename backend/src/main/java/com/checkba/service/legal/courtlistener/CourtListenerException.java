// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.legal.courtlistener;

/**
 * Structured error for CourtListener connector operations and REST API v4 calls.
 * Never carries API tokens or raw Authorization headers.
 */
public class CourtListenerException extends RuntimeException {

    private final String code;
    private final int status;

    public CourtListenerException(String code, int status, String message) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public CourtListenerException(String code, int status, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.status = status;
    }

    public String code() {
        return code;
    }

    public int status() {
        return status;
    }
}

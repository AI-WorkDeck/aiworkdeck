// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import org.springframework.http.HttpStatus;

/**
 * Typed HTTP exception for external Tabular Review share operations (dev-board#2558).
 * Carries an explicit HTTP status and stable machine-readable reason code without leaking internals.
 */
public class TabularShareException extends RuntimeException {

    private final HttpStatus status;
    private final String reason;

    public TabularShareException(HttpStatus status, String reason, String message) {
        super(message);
        this.status = status;
        this.reason = reason;
    }

    public HttpStatus status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    public static TabularShareException badRequest(String reason, String message) {
        return new TabularShareException(HttpStatus.BAD_REQUEST, reason, message);
    }

    public static TabularShareException unauthorized(String reason, String message) {
        return new TabularShareException(HttpStatus.UNAUTHORIZED, reason, message);
    }

    public static TabularShareException forbidden(String reason, String message) {
        return new TabularShareException(HttpStatus.FORBIDDEN, reason, message);
    }

    public static TabularShareException notFound(String reason, String message) {
        return new TabularShareException(HttpStatus.NOT_FOUND, reason, message);
    }

    public static TabularShareException gone(String reason, String message) {
        return new TabularShareException(HttpStatus.GONE, reason, message);
    }

    public static TabularShareException tooManyRequests(String reason, String message) {
        return new TabularShareException(HttpStatus.TOO_MANY_REQUESTS, reason, message);
    }
}

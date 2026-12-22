// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

/** 助理接口的拒绝（dev-board#2588）：带真 HTTP 状态，由 GlobalExceptionHandler 转 {code,message}。 */
public class AssistantException extends IllegalArgumentException {
    private final int status;

    public AssistantException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}

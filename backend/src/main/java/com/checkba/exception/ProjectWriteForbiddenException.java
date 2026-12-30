// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.exception;

import com.checkba.service.LangText;

/** 没有项目写权限。message 与原来一致，回包多带机器可读的 reason=FORBIDDEN（GlobalExceptionHandler），前端据此与其他业务错误区分。 */
public class ProjectWriteForbiddenException extends IllegalArgumentException {
    public static final String REASON = "FORBIDDEN";

    public ProjectWriteForbiddenException() {
        super(LangText.of("无权修改该项目", "You don't have permission to modify this project"));
    }
}

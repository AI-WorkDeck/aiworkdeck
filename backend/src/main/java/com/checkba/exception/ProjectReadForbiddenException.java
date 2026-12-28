// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.exception;

import com.checkba.service.LangText;

/** 打不开这个项目：不是成员，或项目不存在（两种同一个回答）。回包带 reason=FORBIDDEN，前端据此与读取失败区分。 */
public class ProjectReadForbiddenException extends IllegalArgumentException {
    public ProjectReadForbiddenException() {
        super(LangText.of("无权访问该项目", "You don't have permission to access this project"));
    }
}

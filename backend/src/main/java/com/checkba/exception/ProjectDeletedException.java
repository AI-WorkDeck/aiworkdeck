// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.exception;

import com.checkba.service.LangText;

/** dev-board#3020: something tried to save into a case that is being deleted or is already gone; nothing was saved. */
public class ProjectDeletedException extends RuntimeException {
    public static final String REASON = "PROJECT_DELETED";

    public ProjectDeletedException() {
        super(LangText.of("案卷已删除，这次的内容没有保存", "This case has been deleted; nothing was saved"));
    }

    /** The persistence layer wraps whatever is thrown while it commits. */
    public static ProjectDeletedException in(Throwable e) {
        for (int depth = 0; e != null && depth < 20; depth++, e = e.getCause()) {
            if (e instanceof ProjectDeletedException found) return found;
        }
        return null;
    }
}

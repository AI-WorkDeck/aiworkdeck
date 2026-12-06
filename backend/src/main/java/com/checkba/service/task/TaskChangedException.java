// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.service.LangText;

/**
 * dev-board#1980: an edit made from a stale copy of a task (its expectedUpdatedAt is older than the stored one).
 * Saving it would silently undo the newer change, e.g. a deadline the AI just moved, so nothing is saved.
 */
public class TaskChangedException extends IllegalArgumentException {
    public static final String REASON = "TASK_CHANGED";

    public TaskChangedException() {
        super(LangText.of("这条事项在你打开后已在别处修改（例如 AI 或另一个窗口）。为免覆盖较新的内容，本次没有保存；请重新打开查看最新内容后再改。",
                "This task was changed elsewhere after you opened it (for example by the AI or another window). "
                        + "To avoid overwriting the newer version, nothing was saved. Reopen it to see the latest version, then make your change again."));
    }

    public String getReason() {
        return REASON;
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.optimizer;

import com.checkba.model.entity.UserFeedback;

/**
 * 反馈在通知、提交与分支名里的编号（dev-board#1914）。两个云端收件箱的 id 各自从 1 开始，
 * 非主收件箱的反馈带上收件箱短名：#12（主收件箱，与原来一致）vs intl#12；分支键 12 vs intl-12。
 */
public final class FeedbackRef {
    private FeedbackRef() {}

    /** 给人看的编号：#12 / intl#12。 */
    public static String label(UserFeedback fb) {
        return (hasInbox(fb) ? fb.getInbox() : "") + "#" + fb.getId();
    }

    /** 分支名与内存去重用的键：12 / intl-12。 */
    public static String key(UserFeedback fb) {
        return (hasInbox(fb) ? fb.getInbox() + "-" : "") + fb.getId();
    }

    private static boolean hasInbox(UserFeedback fb) {
        return fb.getInbox() != null && !fb.getInbox().isBlank();
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.util.Map;

/** 档案字段现在的值不是调用方看到的那个（expected 不符）：什么都没写，回包 reason=PROFILE_CHANGED 并带上该字段的现状。 */
public class ProfileChangedException extends IllegalArgumentException {
    public static final String REASON = "PROFILE_CHANGED";

    private final transient Map<String, Object> field;

    public ProfileChangedException(Map<String, Object> field) {
        super(LangText.of("内容已在别处改过，这次没有写入。", "This was changed elsewhere, so nothing was written."));
        this.field = field;
    }

    /** 该字段现在的完整读形状，与 GET /profile 的元素一致。 */
    public Map<String, Object> getField() {
        return field;
    }
}

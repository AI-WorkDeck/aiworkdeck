// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.dto;

import com.checkba.model.entity.ClipboardItem;

import java.util.List;

/**
 * GET /api/clipboard 的返回体。
 *
 * <p>剪贴板不再有免费额度（dev-board#2827）。除 {@code items} 外的字段只为已经装在用户机器上的
 * 旧版剪贴板插件保留：它读 {@code limited} / {@code hiddenCount} 决定要不要显示解锁提示，
 * 所以恒为 false / 0 / null，不能删。</p>
 *
 * @param items 本次可见的记录（按分页 limit 截断）
 */
public record ClipboardListResult(
        List<ClipboardItem> items,
        boolean limited,
        long hiddenCount,
        Integer maxItems,
        Integer retentionDays
) {
    public static ClipboardListResult unlimited(List<ClipboardItem> items) {
        return new ClipboardListResult(items, false, 0L, null, null);
    }
}

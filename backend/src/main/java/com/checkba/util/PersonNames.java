// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.util;

import java.util.regex.Pattern;

/**
 * 人名不能用联系方式顶替（QA N6 / N15，负责人决定 2026-12-08）：账户的展示名在没设昵称时是打码手机号或邮箱
 * （「138****8000」「l*****@x.com」），拿它当主办律师、客户负责人或计时人会把联系方式印到业务记录里。
 * 判定与前端 frontend/src/utils/editorAuthor.js isContactIdentifier 一致，改一处要同步另一处。
 */
public final class PersonNames {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+$");
    private static final Pattern PHONE_LIKE = Pattern.compile("^[\\d*]{7,}$");

    private PersonNames() {}

    /** 邮箱或手机号（含打码形式）。 */
    public static boolean isContactIdentifier(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (EMAIL.matcher(v).matches()) return true;
        String compact = v.replaceAll("[\\s\\-()+]", "");
        return PHONE_LIKE.matcher(compact).matches() && compact.chars().filter(Character::isDigit).count() >= 4;
    }

    /** 按顺序取第一个非空、且不是联系方式的名字；都没有回 null。 */
    public static String personName(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank() && !isContactIdentifier(c)) return c.trim();
        }
        return null;
    }
}

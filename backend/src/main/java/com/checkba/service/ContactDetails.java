// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * dev-board#2142 / #2267: a website-bridged account's display name is its masked phone. Client-facing views must not
 * show a lawyer's phone or email, even masked or written with full-width / Arabic-Indic / Persian / Devanagari / Thai
 * digits; this tells such a value apart from a name.
 */
public final class ContactDetails {
    private static final String SPACE = "\t\n\u000B\f\r \u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF";
    private static final String DIGIT = "0-9\uFF10-\uFF19\u0660-\u0669\u06F0-\u06F9\u0966-\u096F\u0E50-\u0E59";
    private static final Pattern PHONE_ALLOWED = Pattern.compile("[+" + DIGIT + "*xX#()" + SPACE + ".\\-]{5,}");
    private static final Pattern DIGIT_OR_STAR = Pattern.compile("[" + DIGIT + "*]");

    private ContactDetails() {}

    /** A phone number (masked or not) or an email address: contact details, not a name. */
    public static boolean looksLike(String value) {
        if (value == null) return false;
        String v = trimSpace(value);
        if (v.isEmpty()) return false;
        if (v.contains("@")) return true;
        if (!PHONE_ALLOWED.matcher(v).matches()) return false;
        int count = 0;
        Matcher m = DIGIT_OR_STAR.matcher(v);
        while (m.find()) {
            if (++count >= 5) return true;
        }
        return false;
    }

    private static String trimSpace(String value) {
        int start = 0, end = value.length();
        while (start < end && isSpace(value.charAt(start))) start++;
        while (end > start && isSpace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || c == '\u0085' || c == '\u00A0' || c == '\u1680'
                || (c >= '\u2000' && c <= '\u200A') || c == '\u2028' || c == '\u2029'
                || c == '\u202F' || c == '\u205F' || c == '\u3000' || c == '\uFEFF';
    }
}

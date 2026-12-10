// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

/**
 * dev-board#2142: a website-bridged account's display name is its masked phone. Client-facing views must not show a
 * lawyer's phone or email, even masked; this tells such a value apart from a name.
 */
public final class ContactDetails {
    private ContactDetails() {}

    /** A phone number (masked or not) or an email address: contact details, not a name. */
    public static boolean looksLike(String value) {
        if (value == null || value.isBlank()) return false;
        String v = value.strip();
        if (v.contains("@")) return true;
        return v.matches("[+0-9*xX#()\\s.\\-]{5,}") && v.replaceAll("[^0-9*]", "").length() >= 5;
    }
}

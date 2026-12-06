// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一段原文里是否写明了某个具体日期（dev-board#1985：task_create 的 dateBasis=DOCUMENT 要求摘录里真有这个日期）。
 * 认 2027-03-01 / 2027/3/1 / 2027.3.1 / 2027年3月1日 / 二〇二七年三月一日 / March 1, 2027 / 1 March 2027。
 */
final class DateMentions {

    private static final Pattern NUMERIC = Pattern.compile("(\\d{4})\\s*[-/.年]\\s*(\\d{1,2})\\s*[-/.月]\\s*(\\d{1,2})");
    private static final Pattern CHINESE = Pattern.compile("([〇零一二三四五六七八九]{4})年([一二三四五六七八九十]{1,3})月([一二三四五六七八九十]{1,3})[日号]");
    private static final Pattern EN_MDY = Pattern.compile("\\b([a-z]{3,9})\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,?\\s+(\\d{4})\\b");
    private static final Pattern EN_DMY = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?([a-z]{3,9})\\.?,?\\s+(\\d{4})\\b");
    private static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("jan", 1), Map.entry("feb", 2), Map.entry("mar", 3), Map.entry("apr", 4), Map.entry("may", 5),
            Map.entry("jun", 6), Map.entry("jul", 7), Map.entry("aug", 8), Map.entry("sep", 9), Map.entry("oct", 10),
            Map.entry("nov", 11), Map.entry("dec", 12));
    private static final String CN_DIGITS = "〇一二三四五六七八九";

    private DateMentions() {
    }

    static boolean mentions(String text, LocalDate date) {
        if (text == null || date == null) return false;
        Matcher m = NUMERIC.matcher(text);
        while (m.find()) {
            if (same(date, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)))) return true;
        }
        m = CHINESE.matcher(text.replace('零', '〇'));
        while (m.find()) {
            int y = 0;
            for (char c : m.group(1).toCharArray()) y = y * 10 + CN_DIGITS.indexOf(c);
            if (same(date, y, cnSmall(m.group(2)), cnSmall(m.group(3)))) return true;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        m = EN_MDY.matcher(lower);
        while (m.find()) {
            Integer mon = month(m.group(1));
            if (mon != null && same(date, Integer.parseInt(m.group(3)), mon, Integer.parseInt(m.group(2)))) return true;
        }
        m = EN_DMY.matcher(lower);
        while (m.find()) {
            Integer mon = month(m.group(2));
            if (mon != null && same(date, Integer.parseInt(m.group(3)), mon, Integer.parseInt(m.group(1)))) return true;
        }
        return false;
    }

    private static Integer month(String word) {
        return word.length() < 3 ? null : MONTHS.get(word.substring(0, 3));
    }

    /** 一 … 三十一。 */
    private static int cnSmall(String s) {
        int ten = s.indexOf('十');
        if (ten < 0) return CN_DIGITS.indexOf(s.charAt(0));
        int tens = ten == 0 ? 1 : CN_DIGITS.indexOf(s.charAt(0));
        int ones = ten == s.length() - 1 ? 0 : CN_DIGITS.indexOf(s.charAt(ten + 1));
        return tens * 10 + ones;
    }

    private static boolean same(LocalDate date, int y, int mo, int d) {
        try {
            return LocalDate.of(y, mo, d).equals(date);
        } catch (DateTimeException e) {
            return false;
        }
    }
}

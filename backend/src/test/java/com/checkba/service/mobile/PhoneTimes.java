// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.TimeZone;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 发给手机的回包里，时间只有「UTC、到秒、Z 结尾」与纯日期两种写法，看不出电脑在哪个时区。 */
public final class PhoneTimes {

    public static final String UTC = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ";
    private static final String DATE = "\\d{4}-\\d\\d-\\d\\d";
    private static final Pattern STARTS_LIKE_A_DATE = Pattern.compile("^" + DATE);
    private static final Pattern OFFSET = Pattern.compile("\\d\\d:\\d\\d(:\\d\\d(\\.\\d+)?)?\\s*[+-]\\d\\d:?\\d\\d");

    private PhoneTimes() {
    }

    /** 走遍整个回包；返回其中 UTC 时刻的个数，调用方据此确认不是空跑。 */
    public static int check(JsonNode node) {
        int found = 0;
        for (JsonNode child : node) found += check(child);
        if (!node.isTextual()) return found;
        String text = node.asText();
        assertFalse(OFFSET.matcher(text).find(), "an offset tells where the computer is: " + text);
        assertFalse(text.contains(TimeZone.getDefault().getID()), "the computer's time zone: " + text);
        if (!STARTS_LIKE_A_DATE.matcher(text).find()) return found;
        assertTrue(text.matches(UTC) || text.matches(DATE), "neither a UTC time nor a plain date: " + text);
        return text.matches(UTC) ? found + 1 : found;
    }
}

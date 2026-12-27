// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.memory;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 第二轮审查 E：认本案名称的正则遇到故意构造的长输入不能卡住保存。 */
class MatterNamesRegexTimingTest {

    private static final long LIMIT_MS = 500;

    @Test
    void courtNumberDoesNotBacktrackOnLongRunsOfSpaces() {
        String text = "（2026）京".repeat(1) + " ".repeat(20_000) + "x" + " ".repeat(20_000) + "号";
        assertFalse(timed("COURT_NUMBER", text), "nothing to match");
        assertTrue(pattern("COURT_NUMBER").matcher("引用时写（2026）京01民初123号").find(), "still finds a real case number");
    }

    @Test
    void englishCompanyEndingDoesNotBacktrackOnLongRunsOfSpaces() {
        assertFalse(timed("COMPANY_END_EN", "Acme" + " ".repeat(40_000) + "x"), "nothing to strip");
        assertTrue(pattern("COMPANY_END_EN").matcher("Acme Trading Co., Ltd.").find(), "still strips a real ending");
    }

    private static boolean timed(String field, String text) {
        Pattern p = pattern(field);
        long start = System.nanoTime();
        boolean found = p.matcher(text).find();
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println(field + " took " + ms + " ms on " + text.length() + " chars");
        assertTrue(ms < LIMIT_MS, field + " took " + ms + " ms");
        return found;
    }

    private static Pattern pattern(String field) {
        try {
            java.lang.reflect.Field f = MatterNames.class.getDeclaredField(field);
            f.setAccessible(true);
            return (Pattern) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}

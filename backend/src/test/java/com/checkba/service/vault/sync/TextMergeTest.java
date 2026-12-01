// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TextMergeTest {

    @Test
    void cleanMergeOfDifferentLines() {
        TextMerge.Result r = TextMerge.merge3("a\nb\nc\n", "A\nb\nc\n", "a\nb\nC\n");
        assertFalse(r.conflict());
        assertEquals("A\nb\nC\n", r.text());
    }

    @Test
    void sameLineIsAConflict() {
        assertTrue(TextMerge.merge3("x\n", "y\n", "z\n").conflict());
    }

    @Test
    void trivialCasesAndMissingFinalNewline() {
        assertEquals("t", TextMerge.merge3("b", "b", "t").text());
        assertEquals("o", TextMerge.merge3("b", "o", "b").text());
        assertEquals("1\n2 edited\n3", TextMerge.merge3("1\n2\n3", "1\n2 edited\n3", "1\n2\n3").text());
        TextMerge.Result r = TextMerge.merge3("1\n2\n3", "1 a\n2\n3", "1\n2\n3 b");
        assertFalse(r.conflict());
        assertEquals("1 a\n2\n3 b", r.text());
        assertTrue(TextMerge.merge3(null, "mine", "theirs").conflict());
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 与前端 tests/lowa-unit/editorAuthor.test.mjs 的 isContactIdentifier 用例同口径。 */
class PersonNamesTest {
    @Test
    void contactIdentifiers() {
        for (String v : new String[]{"138****8000", "13800138000", "+86 138 0013 8000", "l*****@example.com", "a@b.co"})
            assertTrue(PersonNames.isContactIdentifier(v), v);
        for (String v : new String[]{"陈思远", "Jane Doe", "Lawyer 7", "2026", "", "*******"})
            assertFalse(PersonNames.isContactIdentifier(v), v);
        assertFalse(PersonNames.isContactIdentifier(null));
    }

    @Test
    void personNameSkipsBlanksAndContactIdentifiers() {
        assertEquals("陈思远", PersonNames.personName("138****8000", " ", null, " 陈思远 "));
        assertNull(PersonNames.personName("138****8000", "l*****@example.com"));
    }
}

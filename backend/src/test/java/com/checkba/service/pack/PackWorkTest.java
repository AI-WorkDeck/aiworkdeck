// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.pack;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2416: work on a component's service is counted while it runs, per pack, and closing twice is harmless. */
class PackWorkTest {
    @Test
    void countsWorkPerPackUntilClosed() {
        assertFalse(PackWork.inUse("kokoro-runtime-test"));
        PackWork a = PackWork.start("kokoro-runtime-test");
        try (PackWork b = PackWork.start("kokoro-runtime-test")) {
            assertTrue(PackWork.inUse("kokoro-runtime-test"));
            assertFalse(PackWork.inUse("asr-runtime-test"), "other packs are not affected");
        }
        assertTrue(PackWork.inUse("kokoro-runtime-test"), "one job still running");
        a.close();
        a.close();
        assertFalse(PackWork.inUse("kokoro-runtime-test"));
    }
}

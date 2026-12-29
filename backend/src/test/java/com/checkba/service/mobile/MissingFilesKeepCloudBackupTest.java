// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3025, the reproduction: files only missing on the computer lost their cloud copy within a minute. */
class MissingFilesKeepCloudBackupTest extends DesktopBackupFixture {

    @ParameterizedTest(name = "{0} of 10 files missing on the computer")
    @ValueSource(ints = {1, 5, 10})
    void paidDesktopDeletesTheMissingFilesButTheirBytesStay(int missing) throws Exception {
        Desktop desktop = new Desktop(10);
        List<com.checkba.model.entity.MobileFileBackup> before = desktop.rows();

        desktop.lose(missing);
        desktop.minutes(3);

        assertEquals(10, desktop.rows().size(), "every backup row is still there");
        assertTrue(before.stream().allMatch(DesktopBackupFixture::bytesExist), "every backup object is still on disk");
        assertEquals(missing, desktop.rows().stream().filter(row -> row.isPendingDeletion()).count(), "the desktop did ask to delete them");
        assertEquals(10 - missing, desktop.onPhone().size(), "the phone no longer lists them");
        assertEquals(10 - missing, json("GET", "/api/mobile/backup/files?deviceId=" + desktop.device, desktop.session, null).path("files").size());
        assertEquals(bytes(desktop.tree), quota.usedBytes(desktop.userId), "they take no space");
        assertEquals(bytes(desktop.tree), quota.usedBytes(desktop.userId, true), "and are not metered");
        assertFalse(json("GET", "/api/mobile/backup-consent", desktop.session, null).path("cleanupPending").asBoolean());
    }
}

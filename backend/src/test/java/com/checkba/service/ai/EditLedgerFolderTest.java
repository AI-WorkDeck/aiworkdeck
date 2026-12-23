// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.brand.BrandTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The edit ledger holds text of documents: it belongs into the data folder of this product, not into the one of another. */
class EditLedgerFolderTest {

    @TempDir
    Path home;

    @Test
    void eachBrandWritesIntoItsOwnDataFolder() throws Exception {
        String userHome = System.getProperty("user.home"), override = System.getProperty("awd.editLedger.dir");
        System.setProperty("user.home", home.toString());
        System.clearProperty("awd.editLedger.dir");
        try {
            BrandTestSupport.with("acme", () -> new EditLedgerFiles(true).write(1L, "c", 2L, "text".getBytes()));
            assertTrue(Files.isDirectory(home.resolve(".acmedesk/edit-ledger")));
            assertFalse(Files.exists(home.resolve(".aiworkdeck")), "nothing in the folder of AI WorkDeck");
            assertEquals(home.resolve(".aiworkdeck/edit-ledger"), EditLedgerFiles.defaultDir());
        } finally {
            System.setProperty("user.home", userHome);
            if (override != null) System.setProperty("awd.editLedger.dir", override);
        }
    }
}

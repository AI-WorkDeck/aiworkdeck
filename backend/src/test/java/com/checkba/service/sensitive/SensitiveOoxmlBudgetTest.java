// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** CEO review #1880 item 4: one unpacked-size budget for a file and everything embedded in it. */
class SensitiveOoxmlBudgetTest {
    @TempDir Path dir;
    private final long savedBytes = SensitiveOoxml.maxUnpackedBytes;

    @AfterEach void restoreLimits() { SensitiveOoxml.maxUnpackedBytes = savedBytes; }

    private static byte[] zip(String[][] parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String[] part : parts) {
                zip.putNextEntry(new ZipEntry(part[0]));
                zip.write(part[1].getBytes());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void nestedPackagesShareTheOuterBudget() throws Exception {
        String filler = "x".repeat(60_000);
        byte[] inner = zip(new String[][] {{"xl/workbook.xml", "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"/>"},
                {"xl/media/filler.bin", filler}});
        ByteArrayOutputStream outer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(outer)) {
            zip.putNextEntry(new ZipEntry("ppt/presentation.xml"));
            zip.write("<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"/>".getBytes());
            zip.closeEntry();
            for (int i = 0; i < 3; i++) {
                zip.putNextEntry(new ZipEntry("ppt/embeddings/Microsoft_Excel_Worksheet" + i + ".xlsx"));
                zip.write(inner);
                zip.closeEntry();
            }
        }
        Path file = dir.resolve("deck.pptx");
        Files.write(file, outer.toByteArray());
        // Each package alone fits in 150 KB; together (outer entries + three unpacked fillers) they do not.
        SensitiveOoxml.maxUnpackedBytes = 150_000;
        var error = assertThrows(IllegalArgumentException.class, () -> new SensitiveOoxml(file));
        assertTrue(error.getMessage().contains("过大") || error.getMessage().contains("too large"), error.getMessage());
        SensitiveOoxml.maxUnpackedBytes = 1_000_000;
        assertDoesNotThrow(() -> new SensitiveOoxml(file));
    }
}

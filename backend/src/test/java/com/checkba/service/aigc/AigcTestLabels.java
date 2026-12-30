// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.mobile.AigcLabel;
import com.checkba.service.site.SiteProfileService;
import com.checkba.service.site.SiteProperties;
import com.checkba.service.site.SiteStateFile;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** The label service of a desktop, with its records in a test folder. */
public final class AigcTestLabels {

    public static final String COMPANY = "北京京微资易科技有限公司";

    private AigcTestLabels() {}

    public static AigcLabelLedger ledger(Path dir) { return new AigcLabelLedger(dir.resolve("aigc-labels")); }

    /** The desktop of the mainland site; {@code platform} false = the user's own key or a model on this computer. */
    public static AigcFileLabels mainland(Path dir, boolean platform) {
        return of(true, "https://www.aiworkdeck.com", "cn", dir, platform);
    }

    public static AigcFileLabels international(Path dir) {
        return of(true, "https://www.workdeck.ai", "intl", dir, true);
    }

    /** An empty {@code site} is a computer where nobody has chosen one yet. */
    public static AigcFileLabels of(boolean localMode, String address, String site, Path dir, boolean platform) {
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.isDomesticPlatform()).thenReturn(platform);
        Path state = dir.resolve(site.isEmpty() ? "site-state-none" : "site-state");
        try {
            if (!site.isEmpty()) SiteStateFile.write(state, new SiteStateFile.State(site, "2027-01-01T00:00:00Z", "test"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return new AigcFileLabels(localMode,
                new SiteProfileService(localMode, address, site, state.toString(), new SiteProperties()),
                models, ledger(dir));
    }

    public static byte[] sample(String ext) {
        try {
            return AigcFileMarkTest.sample(ext);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A file that already has a record; its number is not in any ledger. */
    public static byte[] marked(String ext, String id) {
        return marked(sample(ext), ext, id);
    }

    public static byte[] marked(byte[] file, String ext, String id) {
        return AigcFileMark.write(file, ext, AigcLabel.content(COMPANY, id));
    }

    public static String record(byte[] file, String ext) { return AigcFileMark.read(file, ext); }

    /** Asserts the file has the full record and returns its number. */
    public static String numberIn(byte[] file, String ext) {
        String record = record(file, ext);
        assertNotNull(record, "the file has no record");
        assertTrue(AigcLabel.isContent(record), record);
        try {
            var json = new ObjectMapper().readTree(record);
            assertEquals(COMPANY, json.path("ContentProducer").asText());
            return json.path("ProduceID").asText();
        } catch (java.io.IOException e) {
            throw new AssertionError(record, e);
        }
    }

    /** Asserts the file is marked and its number leads to that generation on this computer. */
    public static AigcLabelLedger.Entry entryOf(byte[] file, String ext, Path dir, String source) {
        var entry = ledger(dir).find(numberIn(file, ext));
        assertNotNull(entry, "the number leads nowhere");
        assertEquals(source, entry.source());
        return entry;
    }
}

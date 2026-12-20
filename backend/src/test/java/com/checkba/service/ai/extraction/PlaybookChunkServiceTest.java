// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlaybookChunkServiceTest {
    @Test void maximumDocumentStillFitsPromptBudgetAndReadsAtLeastOneSection() {
        String text = ("General rule outline with a deliberately long heading.\n".repeat(40000))
                .substring(0, PlaybookChunkService.MAX_DOCUMENT_CHARS);
        var selected = PlaybookChunkService.select(text, "rule", 30000);
        assertTrue(selected.text().length() <= 30000);
        assertTrue(selected.charsRead() > 0);
        assertEquals(PlaybookChunkService.MAX_DOCUMENT_CHARS, selected.charsTotal());
    }
    @Test void lateProhibitionIsSelectedWithHonestFullOutlineAndVersion() {
        String critical = "42. Assignment\nAssignment to competitors is prohibited.\n";
        String text = "1. General\n" + "Neutral introduction.\n".repeat(1800) + critical;
        assertTrue(text.indexOf(critical) > 35000);
        var selected = PlaybookChunkService.select(text, "Assignment", 30000);
        assertTrue(selected.text().contains(critical));
        assertTrue(selected.text().contains("Full section/chunk index"));
        assertTrue(selected.text().contains("NOT read"));
        assertTrue(selected.text().length() <= 30000);
        assertTrue(selected.charsRead() < selected.charsTotal());
        assertNotEquals(PlaybookChunkService.hash(text), PlaybookChunkService.hash(text + "Revision"));
        var shortRules = PlaybookChunkService.select(critical, "Assignment", 30000);
        assertEquals(critical, shortRules.text());
        assertEquals(shortRules.charsRead(), shortRules.charsTotal());
    }
}

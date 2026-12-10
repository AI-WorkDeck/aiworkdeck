// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Patrol 1203-0250: contract review read the "all changes accepted" text and reported compliance
 * that rested on the AI's unaccepted insertion. The review now tells the user how many tracked
 * changes are still pending; this pins the count.
 */
class PendingTrackedChangesCountTest {

    @Test
    void countsInsertionsAndDeletionsOnly() {
        String xml = "<w:body><w:p>"
                + "<w:del w:id=\"1\" w:author=\"AI\"><w:r><w:delText>签约后三日内预付全款</w:delText></w:r></w:del>"
                + "<w:ins w:id=\"2\" w:author=\"AI\"><w:r><w:t>验收合格后三日内支付</w:t></w:r></w:ins>"
                + "<w:ins w:id=\"3\"/>"
                + "<w:tblBorders><w:insideH w:val=\"single\"/><w:insideV w:val=\"single\"/></w:tblBorders>"
                + "</w:p></w:body>";
        assertEquals(3, DocumentTextService.countPendingRevisions(xml));
    }

    @Test
    void cleanDocumentHasNone() {
        assertEquals(0, DocumentTextService.countPendingRevisions("<w:body><w:p><w:r><w:t>第二条 价款</w:t></w:r></w:p></w:body>"));
        assertEquals(0, DocumentTextService.countPendingRevisions(""));
        assertEquals(0, DocumentTextService.countPendingRevisions(null));
    }
}

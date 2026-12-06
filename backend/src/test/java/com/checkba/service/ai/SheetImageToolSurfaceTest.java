// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#1984: in an xlsx session the AI had no image tool at all (doc_insert_image is Writer-only
 * by prefix), so it invented "sheet_add_image" and told users to use a non-existent Insert > Image menu.
 * The real sheet_add_image must be visible in xlsx sessions and put back when the user mentions a picture
 * (the xlsx core set is at its cap, so it is offered by keyword, like borders and column widths).
 */
class SheetImageToolSurfaceTest {

    @Test
    void sheetAddImageIsOfferedInSpreadsheetSessions() {
        assertTrue(ClientCapabilityService.visibleForDocKind("sheet_add_image", ClientCapabilityService.DOC_KIND_SHEET));
        assertFalse(ClientCapabilityService.visibleForDocKind("sheet_add_image", ClientCapabilityService.DOC_KIND_WRITER));
        assertFalse(ClientCapabilityService.visibleForDocKind("doc_insert_image", ClientCapabilityService.DOC_KIND_SHEET));
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true);
        assertTrue(policy.toolsHintedBy("把项目里的关系图.png 插入到费用明细工作表 A1", ClientCapabilityService.DOC_KIND_SHEET).contains("sheet_add_image"));
        assertTrue(policy.toolsHintedBy("put this picture into the workbook at B3", ClientCapabilityService.DOC_KIND_SHEET).contains("sheet_add_image"));
    }
}

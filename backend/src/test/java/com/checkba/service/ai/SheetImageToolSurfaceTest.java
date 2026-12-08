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

    /** Patrol 1203-1310: in a Word session the image tool was hidden until the model listed tools, so it first told the user images could not be inserted. */
    @Test
    void docInsertImageIsPutBackWhenTheUserAsksForAPictureInWord() {
        assertTrue(ClientCapabilityService.visibleForDocKind("doc_insert_image", ClientCapabilityService.DOC_KIND_WRITER));
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true);
        assertTrue(policy.toolsHintedBy("请把项目里的「Litigation Visualization/当事人法律关系图/当事人法律关系图.png」这张图插入到当前文档开头，并在图下方加一行图注「图1 当事人法律关系图」。",
                ClientCapabilityService.DOC_KIND_WRITER).contains("doc_insert_image"));
        assertTrue(policy.toolsHintedBy("Insert the company logo at the top of this letter", ClientCapabilityService.DOC_KIND_WRITER).contains("doc_insert_image"));
        assertFalse(policy.toolsHintedBy("把第三条的违约金改成 10%", ClientCapabilityService.DOC_KIND_WRITER).contains("doc_insert_image"));
    }
}

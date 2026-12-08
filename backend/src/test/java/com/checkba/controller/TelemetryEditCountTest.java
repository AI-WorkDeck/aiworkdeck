// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * patrol 20261205-0350: Local Usage Statistics showed "AI edit actions 0" next to 162 tool calls
 * (Replace at anchor, Add comment, Format cells, Write cells). AI edits are counted from ai.tool.
 */
class TelemetryEditCountTest {

    private static Map<String, Object> tool(String name, boolean success) {
        return Map.of("toolName", name, "success", success, "durationMs", 12);
    }

    @Test
    void successfulDocumentWritesCountAsAiEdits() {
        assertTrue(TelemetryController.isAiEdit(tool("doc_replace_at_anchor", true)));
        assertTrue(TelemetryController.isAiEdit(tool("doc_add_comment", true)));
        assertTrue(TelemetryController.isAiEdit(tool("sheet_format_cells", true)));
        assertTrue(TelemetryController.isAiEdit(tool("sheet_write_cells", true)));
        assertTrue(TelemetryController.isAiEdit(
                Map.of("toolName", "create_word_document", "success", true, "fileEffect", "ADDED")));
    }

    @Test
    void readsFailuresAndNonFileToolsDoNot() {
        assertFalse(TelemetryController.isAiEdit(tool("doc_get_document_text", true)));
        assertFalse(TelemetryController.isAiEdit(tool("sheet_read_range", true)));
        assertFalse(TelemetryController.isAiEdit(tool("doc_replace_at_anchor", false)));
        assertFalse(TelemetryController.isAiEdit(tool("web_search", true)));
        assertFalse(TelemetryController.isAiEdit(Map.of()));
    }
}

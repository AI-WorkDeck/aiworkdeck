// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PLAN 模式放行的工具（dev-board#1978）：只有真实只读的内置工具；写入、破坏性、未知工具一律不放。 */
class ReadOnlyToolsTest {

    @Test
    void onlyReadOnlyBuiltinToolsQualify() {
        ToolRegistry registry = new ToolRegistry(RealToolBeans.instantiateAll(), new PluginService(), new ClientCapabilityService());
        registry.init();
        for (String read : List.of("read_file", "list_files", "extract_file_text", "sheet_read_range",
                "doc_get_document_text", "task_list", "deadline_compute", "ask_user")) {
            assertTrue(registry.isReadOnlyTool(read), read);
        }
        for (String write : List.of("write_file", "sheet_write_cells", "doc_start_stream", "task_create",
                "task_update", "move_to_trash", "dispatch_subtask", "memory_write", "no_such_tool")) {
            assertFalse(registry.isReadOnlyTool(write), write);
        }
    }
}

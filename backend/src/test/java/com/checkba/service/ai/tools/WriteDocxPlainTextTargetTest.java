// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** dev-board#2108：用户要 .md，write_docx 却生成了「X.md.docx」。 */
class WriteDocxPlainTextTargetTest {

    private final ProjectFileService files = mock(ProjectFileService.class);
    private final FileTools tools = new FileTools(files, null, mock(EditorBridgeService.class), null,
            mock(ProjectStorageResolver.class), null, null, null, null);

    @Test
    @DisplayName("write_docx 写 .md / .txt 目标：拒绝、不落盘，并指向 write_file 同名")
    void plainTextTargetIsRefusedWithoutWriting() {
        for (Long folder : new Long[]{null, 5L}) {
            String out = tools.write_docx("会议纪要.md", "# 纪要", 1L, folder, null, null);
            assertTrue(out.startsWith("Error"), out);
            assertTrue(out.contains("write_file") && out.contains("会议纪要.md"), out);
            assertFalse(out.contains(".md.docx"), out);
        }
        assertTrue(tools.write_docx("notes.TXT ", "x", 1L, null, null, null).startsWith("Error"));
        verifyNoInteractions(files);
    }

    @Test
    @DisplayName("Word 文件名（含不带扩展名、.docx）不受影响；只认文件名末尾的纯文本扩展名")
    void wordTargetsAreNotRefused() {
        assertNull(FileTools.plainTextTargetRefusal("起诉状.docx"));
        assertNull(FileTools.plainTextTargetRefusal("起诉状"));
        assertNull(FileTools.plainTextTargetRefusal(null));
        assertNull(FileTools.plainTextTargetRefusal("readme.md 摘要.docx"));
        assertNotNull(FileTools.plainTextTargetRefusal("data.json"));
        assertNotNull(FileTools.plainTextTargetRefusal("page.HTML"));
    }
}

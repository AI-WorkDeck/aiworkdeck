// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2109：回收站确认卡原来显示「targetsJson=1 项 (143)」。 */
class TrashConfirmSummaryTest {

    private static final LongFunction<String> NAMES = Map.of(143L, "合同草稿.docx", 144L, "证据清单.xlsx")::get;

    @Test
    @DisplayName("fileId 解析成文件名，不出现参数名和裸 id")
    void idsBecomeFileNames() {
        String q = DestructiveConfirmation.question("移入回收站", "{\"targetsJson\":\"[143]\"}", "q1", "move_to_trash", NAMES).question();
        assertTrue(q.contains("合同草稿.docx"), q);
        assertFalse(q.contains("targetsJson") || q.contains("143") || q.contains("项 ("), q);
    }

    @Test
    @DisplayName("路径只显示文件名；解析不到的 id 显示 #id；超过两项给总数")
    void pathsUnknownIdsAndCount() {
        assertEquals("合同草稿.docx、证据清单.xlsx",
                DestructiveConfirmation.trashSummary("{\"targetsJson\":\"[143, \\\"02 证据/证据清单.xlsx\\\"]\"}", NAMES));
        assertEquals("#999", DestructiveConfirmation.trashSummary("{\"targetsJson\":\"[999]\"}", NAMES));
        String many = DestructiveConfirmation.trashSummary("{\"targetsJson\":\"[143, 144, \\\"a/b/c.pdf\\\", 999]\"}", NAMES);
        assertEquals("合同草稿.docx、证据清单.xlsx 等 4 项", many);
        // 数组直接作为 JSON 数组传入（非字符串）也认
        assertEquals("合同草稿.docx", DestructiveConfirmation.trashSummary("{\"targetsJson\":[143]}", NAMES));
    }

    @Test
    @DisplayName("别的工具、或没有解析器时，仍走原来的通用摘要")
    void otherToolsKeepGenericSummary() {
        String q = DestructiveConfirmation.question("永久删除", "{\"targetsJson\":\"[143]\"}", "q2", "perm_delete", NAMES).question();
        assertTrue(q.contains("143") && !q.contains("targetsJson"), q);
        String noResolver = DestructiveConfirmation.question("移入回收站", "{\"targetsJson\":\"[143]\"}", "q3").question();
        assertTrue(noResolver.contains("143"), noResolver);
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AssignmentPromptTest {

    @AfterEach
    void reset() {
        LangText.reset();
    }

    private static AssistantAssignment a() {
        AssistantAssignment a = new AssistantAssignment();
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要和风险清单");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        return a;
    }

    @Test
    void promptStatesInstructionTriggerAndRules() {
        String zh = AssignmentPrompt.build(a(), List.of(new AssignmentPrompt.FileRef(42L, "起诉状.pdf", null)), null, List.of());
        assertTrue(zh.contains("先出摘要和风险清单"));
        assertTrue(zh.contains("《起诉状.pdf》（文件 ID：42）"));
        assertTrue(zh.contains("不要提问"));
        assertTrue(zh.contains("只读取"));
        assertTrue(zh.contains("出处"));
        assertTrue(zh.contains("<entry>") && zh.contains("<needs>"));

        String en = AppLanguageScope.call("en-US", () -> AssignmentPrompt.build(a(), List.of(), "2026-12-18 09:00",
                List.of(new AssignmentPrompt.FileRef(7L, "NDA.docx", "2026-12-17"))));
        assertTrue(en.contains("Do not ask questions"));
        assertTrue(en.contains("\"NDA.docx\" (file ID: 7, changed 2026-12-17)"));
        assertTrue(en.contains("2026-12-18 09:00"));
    }

    @Test
    void parsesTheEntryBlockAndKeepsTheBodySeparate() {
        String stored = "<process name=\"读文件\"><tool_code>extract_file_text(42)</tool_code><tool_output status=\"SUCCESS\">…</tool_output></process>\n"
                + "<final><entry>\n<title>起诉状摘要与风险</title>\n<did>读了起诉状，列出 3 处风险。</did>\n<needs>请确认第 2 处的诉讼时效。</needs>\n</entry>\n"
                + "# 摘要\n正文（起诉状.pdf 第 2 页）</final>";
        AssignmentPrompt.Entry e = AssignmentPrompt.parse(AssignmentPrompt.visibleAnswer(stored), "新文件摘要");
        assertEquals("起诉状摘要与风险", e.title());
        assertEquals("读了起诉状，列出 3 处风险。", e.did());
        assertEquals("请确认第 2 处的诉讼时效。", e.needs());
        assertEquals("# 摘要\n正文（起诉状.pdf 第 2 页）", e.body());
    }

    @Test
    void missingBlockFallsBackToAFixedSentenceAndTheWholeText() {
        AssignmentPrompt.Entry e = AssignmentPrompt.parse("# 只有正文", "新文件摘要");
        assertEquals(AssignmentTexts.didFallback(), e.did());
        assertNull(e.needs());
        assertEquals("新文件摘要", e.title());
        assertEquals("# 只有正文", e.body());
    }

    @Test
    void titleIsCutTo30AndFileNamesAreSafe() {
        AssignmentPrompt.Entry e = AssignmentPrompt.parse("<entry><title>" + "长".repeat(50) + "</title><did>d</did></entry>x", "t");
        assertEquals(30, e.title().length());
        assertEquals("a b c", AssignmentOutputs.safeName("a/b:c"));
        assertEquals("{\"x\":1,\"origin\":\"assignment\",\"assignmentId\":2,\"runId\":3}",
                AssignmentOutputs.mergedMeta("{\"x\":1}", 2L, 3L));
    }
}

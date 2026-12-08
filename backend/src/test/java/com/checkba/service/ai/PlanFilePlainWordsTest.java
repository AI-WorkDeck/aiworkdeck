// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Patrol 1204-1930: Plan mode saved an English plan full of tool names and file ids
 * ("Use extract_file_text with fileId=31") into the client's matter folder, because the
 * plan template asked for "tools: xxx" on every step. Plans are project files people read.
 */
class PlanFilePlainWordsTest {

    private static String source() throws Exception {
        return Files.readString(Path.of("src/main/java/com/checkba/service/ai/ContextAssemblerService.java"));
    }

    @Test
    void planTemplatesNoLongerAskForToolNamesPerStep() throws Exception {
        String src = source();
        assertFalse(src.contains("使用工具: xxx"), "zh plan template still asks for tool names");
        assertFalse(src.contains("- tools: xxx"), "en plan template still asks for tool names");
        assertFalse(src.contains("使用的工具、预期产出"));
        assertFalse(src.contains("the tools to be used, and the expected deliverables"));
    }

    @Test
    void planTemplatesSayThePlanIsReadByPeopleInTheUsersLanguage() throws Exception {
        String src = source();
        assertTrue(src.contains("计划会存成项目文件") && src.contains("用用户这一轮说话的语言写"));
        assertTrue(src.contains("The plan is saved as a project file") && src.contains("in the language the user wrote in this turn"));
        assertTrue(src.contains("in `<final>`, `<question>`, `<walkthrough>` or `<artifact>`"),
                "plain-words rule must cover the plan artifact");
    }
}

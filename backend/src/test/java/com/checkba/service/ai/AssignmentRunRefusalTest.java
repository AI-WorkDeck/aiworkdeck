// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 拍摄走查 B / C：交办运行里模型收到的拒绝与模式说明是白话，不带工具名、模式名；普通对话不变。 */
class AssignmentRunRefusalTest {

    @AfterEach
    void reset() {
        LangText.reset();
    }

    private static final List<String> INTERNALS = List.of("Error", "ASK", "Ask", "Agent", "standing-instruction", "search_", "doc_list");

    @Test
    void refusalsInAnAssignmentRunArePlainInTheRunLanguage() {
        String zh = AppLanguageScope.call("zh-CN", () -> AgentOrchestrator.assignmentRunRefusal(false));
        assertEquals("这次运行不能使用这个工具，请只用已读到的文件完成。", zh);
        String en = AppLanguageScope.call("en-US", () -> AgentOrchestrator.assignmentRunRefusal(false));
        assertEquals("This tool is not available for this run; please finish using the files you have already read.", en);
        for (String text : List.of(zh, en, AppLanguageScope.call("zh-CN", () -> AgentOrchestrator.assignmentRunRefusal(true)),
                AppLanguageScope.call("zh-CN", () -> AgentOrchestrator.askModeRefusal(true)))) {
            for (String word : INTERNALS) assertFalse(text.contains(word), word + " in " + text);
        }
        assertEquals(AgentOrchestrator.ASK_MODE_TOOL_REFUSAL, AgentOrchestrator.askModeRefusal(false), "ordinary chats unchanged");
    }

    @Test
    void aFailedResultThatNamesAnotherToolIsReplacedInAssignmentRuns() {
        assertTrue(AgentOrchestrator.leaksInternals("Error: no folder 'x' in this project. Call doc_list_project_files to see the folder paths"));
        assertTrue(AgentOrchestrator.leaksInternals("项目文件搜索工具在当前 Ask 模式下不可用"));
        assertFalse(AgentOrchestrator.leaksInternals("Error: file 42 could not be read; try extract_file_text with page=2"));
        String plain = AppLanguageScope.call("zh-CN", AgentOrchestrator::assignmentRunToolError);
        assertTrue(plain.startsWith("错误："), "still reads as a failure to the run");
        for (String word : List.of("ASK", "Agent", "_")) assertFalse(plain.contains(word), plain);
    }

    @Test
    void theAssignmentRunConstraintsNameOnlyTheToolsItHas() {
        for (boolean english : new boolean[]{false, true}) {
            String text = ContextAssemblerService.assignmentRunConstraints(english);
            for (String banned : List.of("search_project", "version_", "doc_list", "web_search", "Agent mode", "Agent 模式", "ASK", "Ask mode")) {
                assertFalse(text.contains(banned), banned);
            }
            assertTrue(text.contains("extract_file_text") && text.contains("review_files") && text.contains("<final>"));
        }
    }
}

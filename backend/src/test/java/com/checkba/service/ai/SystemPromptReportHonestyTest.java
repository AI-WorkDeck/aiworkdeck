// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2255 (review of #2349): both prompt languages carry the report rules, outside the protocol-specific
 * blocks so text-protocol channels get them too: never claim a file was created/saved/changed without a successful
 * tool call this turn; no narration between tool calls; questions, refusals and error stops are not narration.
 */
class SystemPromptReportHonestyTest {

    private static String load(String name) throws Exception {
        try (var in = SystemPromptReportHonestyTest.class.getResourceAsStream("/prompts/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The rule must sit after a protocol block ends and before the next one starts (shared by both protocols). */
    private static void assertSharedRule(String prompt, String rule) {
        int at = prompt.indexOf(rule);
        assertTrue(at >= 0, "missing: " + rule);
        int lastStart = Math.max(prompt.lastIndexOf("<!-- awd:protocol:xml -->", at), prompt.lastIndexOf("<!-- awd:protocol:native -->", at));
        int lastEnd = prompt.lastIndexOf("<!-- awd:protocol:end -->", at);
        assertTrue(lastEnd > lastStart, "rule is inside a protocol-specific block: " + rule);
    }

    @Test
    void chinesePromptCarriesTheReportRules() throws Exception {
        String p = load("system_prompt.md");
        assertSharedRule(p, "**只说做成了的事**");
        assertTrue(p.contains("只有对应的工具调用确实成功过（本轮或此前回合）"));
        assertTrue(p.contains("`<step>` 步骤标签是界面元素"));
        assertTrue(p.contains("## Reporting"));
        assertTrue(p.contains("向用户提问（`ask_user`）、拒绝执行、以及因出错而停下，都不算过程旁白"));
    }

    @Test
    void englishPromptCarriesTheReportRules() throws Exception {
        String p = load("system_prompt.en.md");
        assertSharedRule(p, "**Only report what actually happened**");
        assertTrue(p.contains("the tool call that did it succeeded (in this turn or an earlier one"));
        assertTrue(p.contains("`<step>` labels are UI elements"));
        assertTrue(p.contains("## Reporting"));
        assertTrue(p.contains("Questions to the user (`ask_user`), refusals, and stopping because of an error are not narration"));
    }
}

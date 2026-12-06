// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#1975/#1981：模型自写的工具结果与调用旁的抢答不放行；切分方式不影响结果。 */
class ModelAuthoredResultFilterTest {

    /** #1981 实录形态（缩写）：调用 + 编的结果 + 按编的结果写的回答。 */
    static final String FABRICATED = "<process name=\"查询日程\"><tool_code>task_list({\"projectId\":1})</tool_code>"
            + "<tool_output status=\"SUCCESS\">| 3 | 提交证据目录 | 2026-12-14 10:00 | OPEN |</tool_output></process>"
            + "<final>目前仅有上述 1 项未完成事项。</final>";

    @Test
    void stripsFabricatedOutputAndPreResultFinal() {
        String out = ModelAuthoredResultFilter.strip(FABRICATED);
        assertEquals("<process name=\"查询日程\"><tool_code>task_list({\"projectId\":1})</tool_code></process>", out);
    }

    @Test
    void anySplitGivesTheSameResult() {
        String whole = ModelAuthoredResultFilter.strip(FABRICATED);
        for (int size = 1; size <= 7; size++) {
            ModelAuthoredResultFilter f = new ModelAuthoredResultFilter();
            StringBuilder got = new StringBuilder();
            for (int i = 0; i < FABRICATED.length(); i += size) {
                got.append(f.feed(FABRICATED.substring(i, Math.min(FABRICATED.length(), i + size))));
            }
            got.append(f.flush());
            assertEquals(whole, got.toString(), "chunk=" + size);
            assertTrue(f.droppedAny());
        }
    }

    @Test
    void finalWithoutToolCallIsUntouched() {
        String answer = "<thinking>x</thinking><final>本案 12 月还有 3 项未完成。</final>";
        assertEquals(answer, ModelAuthoredResultFilter.strip(answer));
        ModelAuthoredResultFilter f = new ModelAuthoredResultFilter();
        assertEquals(answer, f.feed(answer) + f.flush());
        assertFalse(f.droppedAny());
    }

    @Test
    void unclosedFabricatedOutputIsDroppedToTheEnd() {
        String text = "<tool_code>sheet_add_image({\"fileId\":\"23\"})</tool_code><tool_output status=\"SUCCESS\">{\"success\":true";
        assertEquals("<tool_code>sheet_add_image({\"fileId\":\"23\"})</tool_code>", ModelAuthoredResultFilter.strip(text));
    }

    @Test
    void lookalikeTagsPassThrough() {
        String text = "<finalize>a</finalize> <tool_outputs/> 1 < 2 <final_note>";
        assertEquals(text, ModelAuthoredResultFilter.strip("<tool_code>x()</tool_code>" + text).substring("<tool_code>x()</tool_code>".length()));
    }
}

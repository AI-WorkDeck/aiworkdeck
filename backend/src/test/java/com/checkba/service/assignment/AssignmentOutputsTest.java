// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 结果文件的命名与「同一次运行只存一份」（dev-board#2509）。 */
class AssignmentOutputsTest {

    @Test
    void datesInTheModelsTitleAreDroppedBecauseTheFileNameAddsOne() {
        assertEquals("本案进展简报", AssignmentOutputs.withoutDates("2026-12-18 本案进展简报"));
        assertEquals("星河诉远帆案进展简报", AssignmentOutputs.withoutDates("星河诉远帆案进展简报（2026.12.18）"));
        assertEquals("本周进展", AssignmentOutputs.withoutDates("本周进展 2026年12月18日"));
        assertEquals("进展", AssignmentOutputs.withoutDates("12月18日进展"));
        assertEquals("Weekly update", AssignmentOutputs.withoutDates("Weekly update (2026/12/18)"));
        assertEquals("被告答辩状摘要与风险清单", AssignmentOutputs.withoutDates("被告答辩状摘要与风险清单"));
        assertEquals("2026-12-18", AssignmentOutputs.withoutDates("2026-12-18"), "a title that is only a date is kept");
        assertEquals("第3号补充协议", AssignmentOutputs.withoutDates("第3号补充协议"));
    }

    @Test
    void anOutputIsRecognisedByItsRunId() {
        String meta = AssignmentOutputs.mergedMeta(null, 4L, 77L);
        assertTrue(AssignmentOutputs.isOutputOf(meta, 77L));
        assertFalse(AssignmentOutputs.isOutputOf(meta, 78L));
        assertFalse(AssignmentOutputs.isOutputOf("{\"origin\":\"blank\",\"runId\":77}", 77L));
        assertFalse(AssignmentOutputs.isOutputOf(null, 77L));
    }
}

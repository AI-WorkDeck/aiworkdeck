// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.insight;

import com.checkba.model.entity.DocInsightEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Patrol 1203-0230: full-document verification results were mostly noise.
 * A generic suffix was offered as a "fuzzy match", 《民法典》 showed up as a missing
 * project file, and statute errors told a desktop lawyer to "see the server log".
 */
class ReferencesNoiseTest {

    @Test
    void aGenericSuffixIsNotAFuzzyMatchForACompany() {
        assertNull(DocInsightService.pickBestCompanyCandidate("示例数据科技有限公司", List.of("科技有限公司"), true));
        // Abbreviation in the text, full name found: still resolved.
        assertEquals("示例数据科技有限公司",
                DocInsightService.pickBestCompanyCandidate("示例数据", List.of("示例数据科技有限公司"), true));
        // Candidate inside a longer query that carries most of it: still resolved.
        assertEquals("示例数据科技有限公司",
                DocInsightService.pickBestCompanyCandidate("北京示例数据科技有限公司", List.of("示例数据科技有限公司"), true));
    }

    @Test
    void theCivilCodeIsAStatuteNotAProjectDocument() {
        var found = DocInsightExtraction.scanDeterministic("依据《民法典》第五百八十五条及《民法典》的规定，参照《房屋租赁合同》执行。");
        assertTrue(found.stream().noneMatch(e -> DocInsightEntity.KIND_DOC.equals(e.kind()) && e.name().contains("民法典")), found.toString());
        assertTrue(found.stream().anyMatch(e -> DocInsightEntity.KIND_LAW.equals(e.kind()) && e.name().equals("《民法典》第五百八十五条")), found.toString());
        assertTrue(found.stream().anyMatch(e -> DocInsightEntity.KIND_LAW.equals(e.kind()) && e.name().equals("《民法典》")), found.toString());
        assertTrue(found.stream().anyMatch(e -> DocInsightEntity.KIND_DOC.equals(e.kind()) && e.name().equals("房屋租赁合同")), found.toString());
    }

    @Test
    void upstreamErrorsDoNotPointAtAServerLog() {
        for (String raw : List.of("boom", "HTTP 500 Internal Server Error")) {
            String reason = DocInsightService.upstreamReason(raw);
            assertFalse(reason.contains("服务端日志") || reason.toLowerCase().contains("server log"), reason);
        }
    }
}

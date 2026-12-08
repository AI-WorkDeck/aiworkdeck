// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/** QA N11: same cases as frontend/tests/continue-seam/continue-seam.test.mjs (continue-seam-cases.json). */
class ContinuationSeamTest {

    @Test
    void everySharedCaseGivesTheSameResultAsTheFrontend() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/continue-seam-cases.json")) {
            JsonNode cases = new ObjectMapper().readTree(in).path("cases");
            assertEquals(true, cases.size() >= 10, "shared cases missing");
            for (JsonNode c : cases) {
                assertEquals(c.path("out").asText(),
                        ContinuationSeam.trimRestart(c.path("cut").asText(), c.path("cont").asText()), c.path("name").asText());
            }
        }
    }

    @Test
    void theSavedRowDropsARestartedCutLine() {
        String prefix = "<final>**建议**\n1. 明确违约金上限。\n2. 设定严格的通知义务与时限";
        // continuation opens its own <final> and re-writes item 2 as "3."
        assertEquals(prefix + " 主张损失时应先书面通知。</final>",
                AgentOrchestrator.joinContinuation(prefix, prefix + "<final>\n3. 设定严格的通知义务与时限 主张损失时应先书面通知。</final>"));
        // proper continuation: unchanged behaviour (only the second <final> is dropped)
        assertEquals(prefix + "，买方应在 3 日内书面通知。</final>",
                AgentOrchestrator.joinContinuation(prefix, prefix + "<final>，买方应在 3 日内书面通知。</final>"));
        // without <final> wrapping
        String plain = "1. 明确上限。\n2. 设定严格的通知义务与时限";
        assertEquals(plain + " 主张…", AgentOrchestrator.joinContinuation(plain, plain + "\n2. 设定严格的通知义务与时限 主张…"));
    }
}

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

    @Test
    void theSavedRowDropsARestartedItemCutInsideItsExplanation() {
        // QA N20 (k2-seam): the cut lands in the explanation line and the model restarts the whole item
        String prefix = "<final>5. **质量标准与检验**\n   明确检验期限。\n\n6. **付款方式与节点**\n   明确预付款比例，应设计成“先验收";
        assertEquals(prefix + "后付款”的流程。\n\n7. **违约责任**</final>",
                AgentOrchestrator.joinContinuation(prefix, prefix
                        + "<final>6. **付款方式与节点**\n   明确预付款比例，应设计成“先验收后付款”的流程。\n\n7. **违约责任**</final>"));
    }

    @Test
    void theSavedRowDropsAPreambleOnlyWithAnExactRestart() {
        String prefix = "<final>三、原告未采取合理措施减轻损失\n根据《民法典》第五百九十一条之规";
        String preamble = "好的，我接着上一段被截断的内容继续撰写：\n\n";
        String restarted = "三、原告未采取合理措施减轻损失\n根据《民法典》第五百九十一条之规定，应当减轻损失。";
        assertEquals(prefix + "定，应当减轻损失。</final>",
                AgentOrchestrator.joinContinuation(prefix, prefix + "<final>" + preamble + restarted + "</final>"));
        String proper = preamble + "定，应当减轻损失。";
        assertEquals(prefix + proper + "</final>",
                AgentOrchestrator.joinContinuation(prefix, prefix + "<final>" + proper + "</final>"));
    }
}

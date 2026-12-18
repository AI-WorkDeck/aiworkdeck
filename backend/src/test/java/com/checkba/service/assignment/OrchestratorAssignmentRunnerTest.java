// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.assignment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 跑到一半额度用完（dev-board#2509）要认成 NO_BALANCE，别的故障不能误认。 */
class OrchestratorAssignmentRunnerTest {

    private static Map<String, Map<String, String>> notices() throws Exception {
        try (InputStream in = OrchestratorAssignmentRunnerTest.class.getResourceAsStream("/i18n/ai-failure-notices.json")) {
            return new ObjectMapper().readValue(in, new TypeReference<>() { });
        }
    }

    @Test
    void quotaKeysRecordedByTheOrchestratorAreQuota() {
        assertTrue(OrchestratorAssignmentRunner.quotaFailure("quotaExhausted", null));
        assertTrue(OrchestratorAssignmentRunner.quotaFailure("balanceTooLowForRequest", "whatever"));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("networkUnreachable", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("account", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("platformCreditsUnavailable", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, null));
    }

    @Test
    void storedQuotaNoticeInAnyLanguageIsQuotaWithoutTheKey() throws Exception {
        Map<String, Map<String, String>> n = notices();
        for (String key : new String[] {"quotaExhausted", "balanceTooLowForRequest"}) {
            for (String text : n.get(key).values()) {
                assertTrue(OrchestratorAssignmentRunner.quotaFailure(null, text), key + ": " + text);
            }
        }
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, n.get("networkUnreachable").get("zh-CN")));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, "模型暂时不可用，请稍后重试"));
    }
}

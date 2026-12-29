// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#471: an editor-bridge timeout means "the backend stopped waiting", not "it did not run".
 * The XML feedback used to end with "the operation did NOT take effect", which beat the timeout
 * text ("may already be written, do not resend") and led to duplicate inserts.
 */
class OutcomeUnknownFeedbackTest {

    @Test
    void bridgeTimeoutIsRecognisedAsOutcomeUnknown() {
        assertTrue(AgentOrchestrator.outcomeUnknown(EditorBridgeService.TIMEOUT_RESULT_JSON));
        assertTrue(AgentOrchestrator.outcomeUnknown(OfficeBridgeService.timeoutResultJson(30)));
        assertTrue(AgentOrchestrator.outcomeUnknown(
                "{\"error\":\"host failed after write\",\"partialResult\":{\"operation\":\"save\",\"outcomeUnknown\":true,\"retryable\":false}}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"文件不存在\"}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"x\", \"outcomeUnknown\": false}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("{\"error\": \"x\", \"partialResult\": {\"outcomeUnknown\": false}}"));
        assertFalse(AgentOrchestrator.outcomeUnknown("Error: outcomeUnknown mentioned in plain text"));
        assertFalse(AgentOrchestrator.outcomeUnknown(null));
    }

    @Test
    void unknownInstructionNeverSaysItFailedAndForbidsResending() {
        String i = AgentOrchestrator.OUTCOME_UNKNOWN_INSTRUCTION;
        assertFalse(i.contains("did NOT take effect"));
        assertTrue(i.contains("Do NOT send the same call again"));
        assertTrue(i.contains("not confirmed"));
    }

    @Test
    void xmlFeedbackSwitchesToTheThirdState() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/checkba/service/ai/AgentOrchestrator.java"));
        assertTrue(src.contains("if (!xmlToolSuccess && outcomeUnknown(result)) {"));
        assertTrue(src.contains("modelStatus = \"UNKNOWN\";"));
        assertTrue(src.contains("instruction = OUTCOME_UNKNOWN_INSTRUCTION;"));
    }
}

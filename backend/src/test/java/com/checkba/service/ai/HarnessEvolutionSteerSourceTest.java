// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Patrol 20261203-0650: project memory held a "Steer Adaptation" rule made of a raw
 * {@code <ask_user_answer id=…>} tag. The lawyer's answer to the AI's own question card was
 * counted as a mid-run correction. Only real mid-run interjections may feed the steer learner.
 */
class HarnessEvolutionSteerSourceTest {

    @Test
    void anAnswerToTheAisQuestionIsNotASteer() {
        var guard = new AgentOrchestrator.RunGuard("conv", "run", 1L);
        // clarification continuation: the original task, then the answer message
        guard.opinionInstructions.add("Draft the engagement letter");
        guard.opinionInstructions.add("<ask_user_answer id=\"ask-mx6m4re\">Hourly</ask_user_answer>");
        assertEquals(List.of(), AgentOrchestrator.steersForEvolution(guard));
    }

    @Test
    void aMidRunInterjectionIsASteer() {
        var guard = new AgentOrchestrator.RunGuard("conv", "run", 1L);
        guard.opinionInstructions.add("Draft the engagement letter");
        guard.opinionInstructions.add("Use the firm's template");
        guard.steerInstructions.add("Use the firm's template");
        assertEquals(List.of("Use the firm's template"), AgentOrchestrator.steersForEvolution(guard));
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.langchain4j.agent.tool.ToolExecutionRequest;

import java.util.List;

/**
 * Validates tool call arguments before handing them back to the orchestrator so truncated
 * or malformed JSON arguments are never executed.
 */
final class OwnAiToolArgs {

    private static final ObjectReader STRICT_READER = new ObjectMapper()
            .reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private OwnAiToolArgs() {
    }

    static boolean areAllValid(List<ToolExecutionRequest> requests) {
        if (requests == null || requests.isEmpty()) return true;
        for (ToolExecutionRequest req : requests) {
            if (req == null || req.name() == null || req.name().isBlank()) return false;
            if (!isValidJsonObject(req.arguments())) return false;
        }
        return true;
    }

    static boolean isValidJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return false;
        try {
            JsonNode node = STRICT_READER.readTree(raw);
            return node != null && node.isObject();
        } catch (Exception e) {
            return false;
        }
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonSchemaElementHelper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /**
     * Converts a LangChain4j {@link JsonSchemaElement} into a JSON-schema Map while preserving
     * {@code $defs} ({@link JsonObjectSchema#definitions()}) and {@code additionalProperties},
     * which LangChain4j 0.36's {@link JsonSchemaElementHelper#toMap(JsonSchemaElement)} drops.
     */
    static Map<String, Object> toSchemaMap(JsonSchemaElement element) {
        if (element == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("type", "object");
            empty.put("properties", Map.of());
            return empty;
        }
        if (element instanceof JsonObjectSchema obj) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "object");
            if (obj.description() != null) {
                out.put("description", obj.description());
            }
            Map<String, Object> props = new LinkedHashMap<>();
            if (obj.properties() != null) {
                for (Map.Entry<String, JsonSchemaElement> e : obj.properties().entrySet()) {
                    props.put(e.getKey(), toSchemaMap(e.getValue()));
                }
            }
            out.put("properties", props);
            if (obj.required() != null && !obj.required().isEmpty()) {
                out.put("required", new ArrayList<>(obj.required()));
            }
            if (obj.additionalProperties() != null) {
                out.put("additionalProperties", obj.additionalProperties());
            }
            if (obj.definitions() != null && !obj.definitions().isEmpty()) {
                Map<String, Object> defs = new LinkedHashMap<>();
                for (Map.Entry<String, JsonSchemaElement> e : obj.definitions().entrySet()) {
                    defs.put(e.getKey(), toSchemaMap(e.getValue()));
                }
                out.put("$defs", defs);
            }
            return out;
        }
        if (element instanceof JsonArraySchema arr) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "array");
            if (arr.description() != null) {
                out.put("description", arr.description());
            }
            if (arr.items() != null) {
                out.put("items", toSchemaMap(arr.items()));
            }
            return out;
        }
        return new LinkedHashMap<>(JsonSchemaElementHelper.toMap(element));
    }
}

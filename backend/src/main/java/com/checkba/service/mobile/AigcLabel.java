// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The implicit label of AI-generated content, GB 45438-2025 Appendix E: key AIGC, seven string values in the order of
 * the standard. Label "1" means "is AI-generated". The service that generates the content is also its first
 * distributor, so both names and both numbers are the same (note 1 there). The reserved values are optional: empty.
 */
public final class AigcLabel {
    /** Width of project_ai_message.aigc_label. */
    private static final int MAX = 1000;
    private static final List<String> FIELDS = List.of("Label", "ContentProducer", "ProduceID", "ReservedCode1", "ContentPropagator", "PropagateID", "ReservedCode2");
    private static final Pattern NUMBER = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private AigcLabel() {}

    /** null for an answer without a number: from before the label, or from a server that names no provider. */
    static String of(String producer, String produceId) {
        if (producer == null || produceId == null) return null;
        return "{\"AIGC\":" + content(producer, produceId) + "}";
    }

    /** The value of the key AIGC: what a file holds, where the key is the name of the property (dev-board#3049). */
    public static String content(String producer, String produceId) {
        return JSON.createObjectNode().put("Label", "1")
                .put("ContentProducer", producer).put("ProduceID", produceId).put("ReservedCode1", "")
                .put("ContentPropagator", producer).put("PropagateID", produceId).put("ReservedCode2", "").toString();
    }

    /** Is this the content of a label of generated content, by us or by another service? Decides what may be copied. */
    public static boolean isContent(String value) {
        if (value == null || value.length() > MAX) return false;
        try {
            return JSON.readTree(value).path("Label").isValueNode();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false;
        }
    }

    /** The label of a message copied from the cloud, null when it is not one that {@link #of} writes. */
    static String received(JsonNode value) {
        if (!value.isTextual() || value.textValue().length() > MAX) return null;
        try {
            JsonNode label = JSON.readTree(value.textValue()).path("AIGC");
            return FIELDS.stream().allMatch(field -> label.path(field).isTextual()) && "1".equals(label.get("Label").textValue())
                    && NUMBER.matcher(label.get("ProduceID").textValue()).matches() ? value.textValue() : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}

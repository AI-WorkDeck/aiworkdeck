// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The 503 maintenance answer in mobile-v1.yaml: every operation declares it, and its body is the agreed one. */
class MobileMaintenanceContractTest {

    private static final List<String> METHODS = List.of("get", "post", "put", "patch", "delete");
    private static final String MESSAGE = "正在维护，稍后恢复。 / Under maintenance. Please try again later.";

    private static String text;
    private static OpenApiInteractionValidator validator;

    @BeforeAll
    static void load() throws Exception {
        try (var in = MobileMaintenanceContractTest.class.getResourceAsStream("/openapi/mobile-v1.yaml")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        validator = OpenApiInteractionValidator.createForInlineApiSpecification(text).build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyOperationDeclaresTheMaintenanceAnswer() {
        Map<String, Object> spec = new Yaml().load(text);
        List<String> missing = new ArrayList<>();
        int operations = 0;
        for (var path : ((Map<String, Map<String, Object>>) spec.get("paths")).entrySet()) {
            for (String method : METHODS) {
                if (!(path.getValue().get(method) instanceof Map<?, ?> operation)) continue;
                operations++;
                Object answer = ((Map<String, Object>) operation.get("responses")).get("503");
                if (!Map.of("$ref", "#/components/responses/Maintenance").equals(answer)) missing.add(method + " " + path.getKey());
            }
        }
        assertTrue(operations > 0);
        assertEquals(List.of(), missing, "a server under maintenance answers 503 on every path");
    }

    @Test
    void theAgreedBodiesAreValidWithAndWithoutATime() throws Exception {
        assertValid(body(503, "2027-01-03T01:40:00+08:00", MESSAGE));
        assertValid(body(503, null, MESSAGE));
    }

    /** A 503 without the maintenance object is an ordinary server error and stays allowed. */
    @Test
    void anOrdinaryServerErrorIsStillValid() throws Exception {
        assertValid(Map.of("code", 1, "message", "error"));
    }

    @Test
    void aBodyThatIsNotTheAgreedOneIsRejected() throws Exception {
        assertFalse(valid(Map.of("code", 503, "maintenance", Map.of(), "message", MESSAGE)), "until must be there, null when unknown");
        assertFalse(valid(Map.of("code", 503, "maintenance", true, "message", MESSAGE)), "maintenance is an object");
        assertFalse(valid(body(200, null, MESSAGE)), "code is 503");
        assertFalse(valid(body(503, "2027-01-03 01:40", MESSAGE)), "until carries a time zone");
    }

    private static Map<String, Object> body(int code, String until, String message) {
        Map<String, Object> maintenance = new HashMap<>();
        maintenance.put("until", until);
        return Map.of("code", code, "maintenance", maintenance, "message", message);
    }

    private static void assertValid(Map<String, Object> body) throws Exception {
        assertTrue(valid(body), () -> "rejected: " + body);
    }

    private static boolean valid(Map<String, Object> body) throws Exception {
        var response = SimpleResponse.Builder.status(503).withContentType("application/json; charset=utf-8")
                .withBody(new ObjectMapper().writeValueAsString(body)).build();
        return !validator.validateResponse("/api/auth/me", Request.Method.GET, response).hasErrors();
    }
}

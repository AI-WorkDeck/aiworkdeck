// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 档案字段比对的归一化：与前端跑同一份用例。 */
class ProfileValueNormalizeTest {

    @TestFactory
    List<DynamicTest> sharedCases() throws Exception {
        JsonNode cases = new ObjectMapper()
                .readTree(Path.of("../fixtures/project-overview/profile-value-normalize.json").toFile()).path("cases");
        assertTrue(cases.size() > 20, "cases: " + cases.size());
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : cases) {
            String input = c.get("input").textValue();
            String expected = c.get("expected").textValue();
            tests.add(DynamicTest.dynamicTest(c.get("name").asText(), () -> {
                assertEquals(expected, ProjectProfileService.normalizeValue(input));
                assertEquals(expected, ProjectProfileService.normalizeValue(expected), "再归一化一次不变");
            }));
        }
        return tests;
    }
}

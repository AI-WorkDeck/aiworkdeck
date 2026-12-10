// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TestOutputCapTest {

    private static Integer cap(Map<String, String> env) {
        return OpenRouterStreamingChatModel.testOutputCap(env::get);
    }

    @Test
    @DisplayName("QA B5-CONT1：开发/测试环境下 AWD_TEST_AGENT_MAX_OUTPUT_TOKENS 给无上限的请求加上输出上限")
    void honouredOutsideReleaseBuilds() {
        assertEquals(300, cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", "300")));
        assertEquals(300, cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", " 300 ", "AWD_RELEASE_BUILD", "false")));
        assertNull(cap(Map.of()));
    }

    @Test
    @DisplayName("正式发行版（桌面壳注入 AWD_RELEASE_BUILD）一律忽略，安装版永远不受影响")
    void ignoredInReleaseBuilds() {
        assertNull(cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", "300", "AWD_RELEASE_BUILD", "true")));
        assertNull(cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", "300", "AWD_RELEASE_BUILD", "TRUE")));
        assertNull(cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", "300", "AWD_RELEASE_BUILD", "1")));
    }

    @Test
    @DisplayName("非法值不生效")
    void invalidValuesAreIgnored() {
        for (String bad : new String[]{"", "0", "9", "-5", "abc", "1e3", "9999999"}) {
            assertNull(cap(Map.of("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS", bad)), bad);
        }
    }
}

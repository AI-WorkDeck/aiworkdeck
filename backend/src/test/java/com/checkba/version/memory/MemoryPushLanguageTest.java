// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.memory;

import com.checkba.service.AppLanguageScope;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A push of memory notes tells the case library which language to answer in, and keeps the headers it already sends. */
class MemoryPushLanguageTest {

    @Test
    void aPushSaysTheLanguageOfThisComputer() {
        Map<String, String> headers = AppLanguageScope.call("en-US",
                () -> MemoryRepoService.pushHeaders(Map.of("X-Cloud-Epoch", "7")));
        assertEquals("en-US", headers.get("X-App-Language"));
        assertEquals("7", headers.get("X-Cloud-Epoch"));
    }

    @Test
    void aPushInChineseSaysChinese() {
        Map<String, String> headers = AppLanguageScope.call("zh-CN", () -> MemoryRepoService.pushHeaders(Map.of()));
        assertEquals("zh-CN", headers.get("X-App-Language"));
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.service.sensitive.SensitiveTextEngine;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 巡检 1205-2250：同一个词既在「补充敏感词」又在「保留这些值」里，原先被静默保留，副本照样不脱敏发出去。
 * 用户点名要脱的词优先：保留表只用来放过自动识别的误报。
 */
class SensitiveKeepListConflictTest {

    @Test
    void 补充敏感词同时在保留表里_仍然脱敏() {
        String text = "- 巡查：纯文本保存测试。";
        SensitiveTextEngine engine = new SensitiveTextEngine(List.of(), false, List.of("巡查"), List.of("巡查"));
        engine.learn(text);
        List<SensitiveTextEngine.Edit> edits = engine.edits(text);
        assertEquals(1, edits.size());
        assertEquals(2, edits.get(0).start());
        assertEquals(4, edits.get(0).end());
    }

    @Test
    void 保留表仍然放过自动识别的其它值() {
        String text = "巡查与张三签署。";
        SensitiveTextEngine engine = new SensitiveTextEngine(List.of("CHINESE_NAME"), false, List.of("巡查"), List.of("张三"));
        engine.learn(text);
        List<SensitiveTextEngine.Edit> edits = engine.edits(text);
        assertEquals(1, edits.size(), "only 巡查; 张三 stays on the keep list");
        assertEquals(0, edits.get(0).start());
    }
}

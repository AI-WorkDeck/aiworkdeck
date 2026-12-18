// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** promptHash 按插件传来的原值算，与插件端 JSON.stringify 的配方逐字节一致（PR #2405 审阅第 8 条）。 */
class ExtractionColumnTest {

    private static String sha32(String json) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(d).substring(0, 32);
    }

    @Test
    @DisplayName("首尾空白、全角空格、没给的类型与 guidance、选项里的空白：都按原值算")
    void hashesRawValues() throws Exception {
        Map<String, Object> m = new HashMap<>();
        m.put("id", "term");
        m.put("title", " 期限\u3000");
        m.put("prompt", "合同期限是多久？\n");
        m.put("choices", List.of(" 一年", "三年 "));
        ExtractionColumn c = ExtractionColumn.parse(m);
        // JSON.stringify([" 期限　", "合同期限是多久？\n", undefined, [" 一年", "三年 "], undefined || ''])
        assertEquals(sha32("[\" 期限\u3000\",\"合同期限是多久？\\n\",null,[\" 一年\",\"三年 \"],\"\"]"), c.promptHash());
        assertEquals("text", c.type());
    }

    @Test
    @DisplayName("控制字符按 JavaScript 的小写转义；引号与反斜杠照常转义")
    void escapesLikeJavaScript() throws Exception {
        Map<String, Object> m = new HashMap<>();
        m.put("id", "x");
        m.put("title", "a\u0001b\"c\\d");
        m.put("prompt", "");
        m.put("type", "text");
        m.put("guidance", "看补充协议");
        assertEquals(sha32("[\"a\\u0001b\\\"c\\\\d\",\"\",\"text\",[],\"看补充协议\"]"), ExtractionColumn.parse(m).promptHash());
    }
}

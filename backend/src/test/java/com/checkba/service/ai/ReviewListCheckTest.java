// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 批注写入前的整张清单核对（dev-board#2826）。 */
class ReviewListCheckTest {

    private static List<Map<String, Object>> list(String... comments) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : comments) out.add(Map.of("anchorText", "原文" + c, "comment", c));
        return out;
    }

    private static List<Object> kept(String answer, String... comments) {
        return ReviewListCheck.apply(answer, list(comments)).comments().stream().map(c -> c.get("comment")).toList();
    }

    @Test
    @DisplayName("删的删、改的改、没提到的照留；挂的位置不变")
    void dropFixKeep() {
        var out = ReviewListCheck.apply("""
                ```json
                [{"n":1,"do":"drop"},{"n":2,"do":"fix","comment":"乙改"},{"n":9,"do":"drop"}]
                ```""", list("甲", "乙", "丙"));
        assertEquals(List.of(Map.of("anchorText", "原文乙", "comment", "乙改"), Map.of("anchorText", "原文丙", "comment", "丙")), out.comments());
        assertEquals(List.of("甲"), out.removed());
        assertEquals(List.of("乙改"), out.corrected());
    }

    @Test
    @DisplayName("说重复的，指到的那条必须真的留着，否则不删")
    void aProblemNeverDisappearsAsADuplicate() {
        assertEquals(List.of("乙"), kept("[{\"n\":1,\"do\":\"drop\",\"same\":2},{\"n\":2,\"do\":\"keep\"}]", "甲", "乙"));
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"drop\",\"same\":2},{\"n\":2,\"do\":\"drop\",\"same\":1}]", "甲", "乙"));
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"drop\",\"same\":1}]", "甲"));
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"drop\",\"same\":7}]", "甲"));
        assertEquals(1, kept("[{\"n\":1,\"do\":\"drop\",\"same\":2},{\"n\":2,\"do\":\"drop\",\"same\":3},{\"n\":3,\"do\":\"drop\",\"same\":1}]", "甲", "乙", "丙").size());
        // 指到的那条因为别的理由删了：那是另一个判断，这条自己没有被判错，留下
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"drop\",\"same\":2},{\"n\":2,\"do\":\"drop\"}]", "甲", "乙"));
    }

    @Test
    @DisplayName("答非所问、答到一半断了：不动清单")
    void unusableAnswer() {
        for (String bad : new String[]{"", "没有问题", "[]", "[{\"n\":1,\"do\":\"drop\"},{\"n\":2,", "{}"}) {
            assertNull(ReviewListCheck.apply(bad, list("甲", "乙")), bad);
        }
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"fix\",\"comment\":\"\"}]", "甲"));
    }

    @Test
    @DisplayName("批注里写了、合同里没有的长编号由系统指出来；合同里断行的照样认得")
    void inventedCodes() {
        String contract = "统一社会信用代码：91310115MA1K\n3ABCDE，账号 6222000011112222";
        assertEquals(List.of("91310115MA1K3XXXX9"), ReviewListCheck.codesNotIn(contract, "首部写 91310115MA1K3XXXX9，账号 6222000011112222，2026 年"));
        assertTrue(ReviewListCheck.codesNotIn(contract, "代码 91310115MA1K3ABCDE 与附件不符").isEmpty());
        String prompt = ReviewListCheck.prompt("审一下，我方是乙方", contract, list("代码 91310115MA1K3XXXX9 不对", "乙"));
        assertTrue(prompt.contains("系统核对：合同原文里没有 91310115MA1K3XXXX9"));
        assertTrue(prompt.contains("审一下，我方是乙方") && prompt.contains("2. 挂在：原文乙"));
        assertFalse(prompt.contains("%"));
    }
}

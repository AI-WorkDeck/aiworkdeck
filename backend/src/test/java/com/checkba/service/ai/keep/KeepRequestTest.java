// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/** 句子在 {@code keep-ask-sentences.json}：先写好句子，后写规则。quiet 里的一句都不许把问题带出来。 */
class KeepRequestTest {

    private static List<String> wrong(String list, Predicate<String> holds) throws Exception {
        JsonNode all = new ObjectMapper().readTree(KeepRequestTest.class.getResourceAsStream("/keep-ask-sentences.json"));
        List<String> out = new ArrayList<>();
        all.path(list).forEach(s -> { if (!holds.test(s.asText())) out.add(s.asText()); });
        assertTrue(all.path(list).size() > 5);
        return out;
    }

    @Test
    void sentencesThatAskForIt() throws Exception {
        assertEquals(List.of(), wrong("ask", KeepRequest::matches));
    }

    @Test
    void sentencesThatMustStayQuiet() throws Exception {
        assertEquals(List.of(), wrong("quiet", s -> !KeepRequest.matches(s)));
    }

    @Test
    void theLawyerNamedAllMatters() throws Exception {
        assertEquals(List.of(), wrong("allMatters", s -> KeepRequest.allMatters(List.of(s))));
        assertEquals(List.of(), wrong("notAllMatters", s -> !KeepRequest.allMatters(List.of(s))));
    }

    @Test
    void aLongPastedTextIsNotReadThrough() {
        String contract = "请审一下这份合同。\n" + "第几条 双方应当友好协商解决争议。\n".repeat(60) + "以后都按月结算。\n" + "其他约定。\n".repeat(40);
        assertFalse(KeepRequest.matches(contract));
        assertTrue(KeepRequest.matches("以后都照我改的来：\n" + "第几条 双方应当友好协商解决争议。\n".repeat(60)));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> KeepRequest.matches("以后，".repeat(20000)));
    }

    @Test
    void aPastedPageWithOpenTagsTakesNoTime() {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> KeepRequest.matches("<td>甲方<b1><b2>".repeat(20000)));
        assertFalse(KeepRequest.matches("看看这份：\n<稿>\n以后都用书面通知。\n</稿>"));
        assertTrue(KeepRequest.matches("<td>\n以后写函都用全称"));
    }

    @Test
    void aWordAddedWhileTheAnswerWasWrittenCounts() {
        assertTrue(KeepRequest.in(java.util.Arrays.asList(null, "写一封函", "以后都用全称")));
        assertFalse(KeepRequest.in(java.util.Arrays.asList(null, "写一封函", "用全称")));
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 合同审查里律师要的是只写批注、可以改正文、还是没说清（dev-board#2826）。 */
class MarkOnlyRequestTest {

    /** 90 句由另一位写手写成，中英文都有；写的时候没有看过规则。 */
    static Stream<JsonNode> sentences() throws Exception {
        try (InputStream in = MarkOnlyRequestTest.class.getResourceAsStream("/ai/mark-only-sentences.json")) {
            return StreamSupport.stream(new ObjectMapper().readTree(in).spliterator(), false).toList().stream();
        }
    }

    private static String answer(String line) {
        return "<ask_user_answer id=\"q\">\nQuestion: 要不要直接修改正文？\nSelected:\n" + line + "\n</ask_user_answer>";
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sentences")
    @DisplayName("只标注的绝不能放开修改；说不清的也不放开")
    void sentence(JsonNode s) {
        MarkOnlyRequest.Decision want = switch (s.path("meaning").asText()) {
            case "mark" -> MarkOnlyRequest.Decision.MARK;
            case "change" -> MarkOnlyRequest.Decision.EDIT;
            default -> MarkOnlyRequest.Decision.UNCLEAR;
        };
        String said = s.path("said").asText(), earlier = s.path("earlier").asText("");
        List<String> forms = s.path("kind").asText().equals("card") ? List.of(answer("- " + said), answer("Other: " + said)) : List.of(said);
        for (String form : forms) {
            assertEquals(want, MarkOnlyRequest.decide(earlier.isBlank() ? List.of(form) : List.of(earlier, form), null), form);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"按批注修改", "make the changes from the comments", "Go ahead and apply the comments", "按你标出的问题改", "Please review and redline this agreement for the buyer"})
    @DisplayName("收尾时教律师说的那几句，真的能拿到修改")
    void whatWeTellTheUserToSayWorks(String said) {
        assertEquals(MarkOnlyRequest.Decision.EDIT, MarkOnlyRequest.decide(List.of("审一下这份合同，把问题标出来。", said), null), said);
    }

    @Test
    @DisplayName("除了审查和代表哪一方，还有没有别的事要答")
    void onlyReview() {
        String card = answer("- 代表甲方（买方）\nOther: 按你的判断直接审，直接在合同里标。");
        assertTrue(MarkOnlyRequest.onlyReview(List.of("审一下这份合同，把问题标出来。", card), null));
        assertTrue(MarkOnlyRequest.onlyReview(List.of("Please review this contract and mark the problems.", answer("Other: Go ahead on your own judgement and mark it in the contract.")), null));
        assertTrue(MarkOnlyRequest.onlyReview(List.of("审一下这份合同，把问题标出来。", "恒嘉供应链管理有限公司"), "恒嘉供应链管理有限公司"));
        for (String more : new String[]{"审一下这份合同，把问题标出来，再写一封邮件给对方", "审一下，标出问题，争议去哪个法院？", "Review this and tell me the notice period"}) {
            assertFalse(MarkOnlyRequest.onlyReview(List.of(more), null), more);
        }
    }
}

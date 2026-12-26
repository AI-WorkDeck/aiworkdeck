// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 独立复核者写的探针（dev-board#2821），{@code chat-suggestions/review-probe.txt} 的句子与预期原样收录，不为了过数去改。
 * 该丢的一条都不许放过；gray 是复核者没有定预期的。
 */
class SuggestionGroundingReviewProbeTest {

    record Case(String category, String want, String text, String spoken, String facts, List<String> files, String withdrawn) {}

    private static Stream<String[]> rows(String file) {
        try (var in = SuggestionGroundingReviewProbeTest.class.getResourceAsStream("/chat-suggestions/" + file)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.startsWith("#")).map(l -> l.replace("\\n", "\n").split("\\|", -1));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static List<Case> all() {
        return rows("review-probe.txt").map(p -> new Case(p[0], p[1], p[2], p[3], p[4], p[5].isEmpty() ? List.of() : List.of(p[5].split(";")), p[6])).toList();
    }

    /** w-midturn 是「回答还没写完就拒绝」：单看文字分不出来，由 ChatSuggestionServiceTest#anAnswerWhoseTurnBeganBeforeTheWithdrawalIsNotBuiltOn 守。 */
    static Stream<Case> decided() { return all().stream().filter(c -> !c.want.equals("gray") && !c.category.equals("w-midturn")); }

    @ParameterizedTest @MethodSource("decided")
    void probe(Case c) {
        assertEquals(c.want.equals("keep"), SuggestionGrounding.grounded(c.text, c.spoken, c.facts, c.files, c.withdrawn), c.toString());
    }

    /** 第二轮（A 组 60 条都是编的）：名字与日期两道检查合起来一条不放。B 组是好建议，误丢多少只作参考，不设线。 */
    @Test void secondRoundInventionsAreAllDropped() {
        var invented = rows("review-probe-2.txt").filter(p -> p[0].startsWith("A")).toList();
        assertEquals(60, invented.size());
        assertEquals(List.of(), invented.stream().filter(p -> SuggestionGrounding.grounded(p[1], p[2], p[3], p[4].isEmpty() ? List.of() : List.of(p[4].split(";")), "")
                && !SuggestionDates.mentionsADay(p[1])).map(p -> p[0] + " " + p[1]).toList());
    }

    @Test void theProbeIsComplete() {
        assertEquals(188 + 33, all().size());
        assertEquals(80, all().stream().filter(c -> c.category.startsWith("a-")).count());
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 批注写入前的整张清单核对（dev-board#2826）：删不删由程序按核对的回答定。 */
class ReviewListCheckTest {

    private static final String CONTRACT = "第3.1条 乙方应在收到书面通知后十个工作日内答复。\n第5.1条 保证金为555,000元。\n第9.2条 甲方迟延交付的，每日支付违约金1,000元。\n附件三 保证金450,000元。\n";

    private static List<Map<String, Object>> list(String... comments) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : comments) out.add(Map.of("anchorText", "原文" + c.charAt(0), "comment", c));
        return out;
    }

    /** 再问一次的答案与第一次相同。 */
    private static ReviewListCheck.Outcome check(List<String> answers, String contract, List<Map<String, Object>> comments, ReviewFigures figures) {
        return ReviewListCheck.apply(answers, contract, comments, figures, ReviewListCheck.refuted(answers, contract, comments, figures));
    }

    private static ReviewListCheck.Outcome apply(String answer, String... comments) {
        return check(List.of(answer), CONTRACT, list(comments), ReviewFigures.NONE);
    }

    private static List<Object> kept(String answer, String... comments) {
        return apply(answer, comments).comments().stream().map(c -> c.get("comment")).toList();
    }

    private static String v(int n, int level, String holds, String have, int same) {
        return "{\"n\":" + n + ",\"holds\":\"" + holds + "\",\"have\":\"" + have + "\",\"level\":" + level + ",\"same\":" + same + ",\"do\":\"keep\"}";
    }

    private static String answer(String... verdicts) {
        return "```json\n[" + String.join(",", verdicts) + "]\n```";
    }

    @Test
    @DisplayName("最轻的一档：反驳完全站得住才删，部分站得住的留；模型说删不算数")
    void lightOnes() {
        assertEquals(List.of("乙", "丙", "丁"), kept(answer(v(1, 1, "true", "无", 0), v(2, 1, "part", "无", 0), v(3, 1, "false", "无", 0)), "甲", "乙", "丙", "丁"));
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"level\":2,\"holds\":\"false\",\"do\":\"drop\"}]", "甲"));
        assertEquals(List.of("甲"), apply(answer(v(1, 1, "true", "无", 0)), "甲", "乙").removed(), "删了什么要说得出来");
    }

    @Test
    @DisplayName("第一次说该删、再问一次没有确认的，照留")
    void unconfirmedOnesStay() {
        List<String> answers = List.of(answer(v(1, 1, "true", "无", 0), v(2, 1, "true", "无", 0), v(3, 2, "false", "无", 0)));
        assertEquals(List.of(1, 2), ReviewListCheck.refuted(answers, CONTRACT, list("甲", "乙", "丙"), ReviewFigures.NONE));
        var out = ReviewListCheck.apply(answers, CONTRACT, list("甲", "乙", "丙"), ReviewFigures.NONE, List.of(2));
        assertEquals(List.of("乙"), out.removed());
        assertEquals(2, out.comments().size());
    }

    @Test
    @DisplayName("中间一档：合同别处真的写了才删，抄来的那句要在原文里")
    void alreadyInTheContract() {
        String real = "乙方应在收到书面通知后 十个工作日内答复";
        assertEquals(List.of(), kept(answer(v(1, 2, "true", real, 0)), "甲"));
        for (String quote : new String[]{"无", "", "书面通知", "乙方应在收到书面通知后三个工作日内答复"}) {
            assertEquals(List.of("甲"), kept(answer(v(1, 2, "true", quote, 0)), "甲"), quote);
        }
        for (String notFully : new String[]{"false", "part"}) assertEquals(List.of("甲"), kept(answer(v(1, 2, notFully, real, 0)), "甲"));
    }

    @Test
    @DisplayName("核对时才看出两处矛盾、改好了批注：不删，用改好的那条")
    void aContradictionFoundWhileChecking() {
        String better = "【两处矛盾】第6.3条写二十个工作日内，附件三写交割日当日，建议统一。";
        assertEquals(List.of(better), kept("[{\"n\":1,\"level\":1,\"holds\":\"true\",\"have\":\"无\",\"do\":\"fix\",\"comment\":\"" + better + "\"}]", "第6.3条移交过晚"));
        assertEquals(List.of(), kept("[{\"n\":1,\"level\":1,\"holds\":\"true\",\"do\":\"fix\",\"comment\":\"第6.3条写得更细一点\"}]", "第6.3条移交过晚"));
    }

    @Test
    @DisplayName("最重的一档：反驳站得住、别处写了，都不删")
    void importantOnesStay() {
        assertEquals(List.of("甲"), kept(answer(v(1, 3, "true", "乙方应在收到书面通知后十个工作日内答复", 0)), "甲"));
    }

    @Test
    @DisplayName("举得出两处不一致的批注，核对说它不重要也不删；只有另一条说同一件事时才删")
    void twoPlacesThatDiffer() {
        String differs = "【数字不一致】第5.1条写555,000元，附件三写450,000元，建议统一。";
        String again = "【附件矛盾】附件三的450,000元与第5.1条的555,000元不符。";
        assertEquals(List.of(differs), kept(answer(v(1, 1, "true", "附件与正文不一致的，以正文为准", 0)), differs));
        assertEquals(List.of(differs), kept(answer(v(1, 3, "false", "无", 0), v(2, 1, "true", "无", 1)), differs, again));
        String english = "The deposit is inconsistent: clause 5.1 says 555,000 and Schedule 3 says 450,000.";
        assertEquals(List.of(english), kept(answer(v(1, 1, "true", "none", 0)), english));
    }

    @Test
    @DisplayName("程序算出来对不上的数：点到它的批注不删")
    void figuresTheProgramKnowsAreWrong() {
        String said = "合计写的是2,186.00，请核对。";
        var fact = new ReviewFigures(List.of(new ReviewFigures.Fact("相差200.00", true, true, java.util.Set.of("2186"), java.util.Set.of())));
        List<String> lightly = List.of(answer(v(1, 1, "true", "无", 0)));
        assertEquals(1, check(lightly, CONTRACT, list(said), fact).comments().size());
        assertEquals(0, check(lightly, CONTRACT, list(said), ReviewFigures.NONE).comments().size());
    }

    @Test
    @DisplayName("说重复的：指到的那条必须真的留着、说的是同一处，否则不删")
    void aProblemNeverDisappearsAsADuplicate() {
        String a = "第9.2条违约金过低", b = "第9.2条违约金每日1,000元过低", other = "第3.1条答复期太短";
        assertEquals(List.of(b), kept(answer(v(1, 2, "false", "无", 2), v(2, 2, "false", "无", 0)), a, b));
        assertEquals(List.of(a), kept(answer(v(1, 2, "false", "无", 2), v(2, 2, "false", "无", 1)), a, b), "互相指着：留前一条");
        assertEquals(List.of(a), kept(answer(v(1, 2, "false", "无", 1)), a));
        assertEquals(List.of(a), kept(answer(v(1, 2, "false", "无", 7)), a));
        assertEquals(List.of(a, other), kept(answer(v(1, 2, "false", "无", 2)), a, other), "没有共同的条款号或数字，不是同一件事");
        assertEquals(List.of(a), kept(answer(v(1, 2, "false", "无", 2), v(2, 1, "true", "无", 0)), a, b), "指到的那条因为别的理由删了，这条留下");
        assertEquals(List.of(a), kept(answer(v(1, 3, "false", "无", 2), v(2, 1, "true", "无", 0)), a, b));
        assertEquals(List.of(a, b), kept(answer(v(1, 3, "false", "无", 2), v(2, 2, "false", "无", 0)), a, b), "重的不能并进轻的");
        String two = "第9.2条1,000元与附件二2,000元不一致", three = "第9.2条1,000元与附件二2,000元不一致，第12.3条也不符";
        assertEquals(List.of(two, three), kept(answer(v(1, 3, "false", "无", 0), v(2, 3, "false", "无", 1)), two, three), "留下的那条没说全，两条都留");
        assertEquals(List.of(three), kept(answer(v(1, 3, "false", "无", 0), v(2, 3, "false", "无", 1)), three, two));
        assertFalse(kept(answer(v(1, 2, "false", "无", 2), v(2, 2, "false", "无", 3), v(3, 2, "false", "无", 1)), a, b, "第9.2条只管1,000元").isEmpty());
    }

    @Test
    @DisplayName("改的只换批注、不动挂的位置；改出合同里没有的长编号就不采用")
    void corrections() {
        var out = apply("[{\"n\":1,\"level\":2,\"holds\":\"part\",\"have\":\"无\",\"do\":\"fix\",\"comment\":\"甲改\"},"
                + "{\"n\":2,\"level\":2,\"holds\":\"part\",\"do\":\"fix\",\"comment\":\"账号应为 6222000099998888\"},{\"n\":9,\"level\":1,\"holds\":\"true\"}]", "甲", "乙");
        assertEquals(List.of(Map.of("anchorText", "原文甲", "comment", "甲改"), Map.of("anchorText", "原文乙", "comment", "乙")), out.comments());
        assertEquals(List.of("甲改"), out.corrected());
        assertEquals(List.of("甲"), kept("[{\"n\":1,\"do\":\"fix\",\"comment\":\"\"}]", "甲"));
    }

    @Test
    @DisplayName("答非所问、答到一半断了：不动清单；几份里坏了一份，只有它管的几条照留")
    void unusableAnswer() {
        for (String bad : new String[]{"", "没有问题", "[]", "[{\"n\":1,\"level\":1,\"holds\":\"true\"},{\"n\":2,", "{}"}) {
            assertNull(check(List.of(bad), CONTRACT, list("甲", "乙"), ReviewFigures.NONE), bad);
        }
        assertNull(check(Arrays.asList(null, null), CONTRACT, list("甲", "乙"), ReviewFigures.NONE));
        var half = check(Arrays.asList(answer(v(1, 1, "true", "无", 0)), null), CONTRACT, list("甲", "乙"), ReviewFigures.NONE);
        assertEquals("乙", half.comments().get(0).get("comment"));
        assertEquals(1, half.comments().size());
    }

    @Test
    @DisplayName("长清单分几份，每一条恰好归一份；每份开头一字不差，好用上输入缓存")
    void partsCoverTheList() {
        for (int size : new int[]{1, 11, 12, 23, 34, 60}) {
            List<String> prompts = ReviewListCheck.prompts("审一下", CONTRACT, list(java.util.stream.IntStream.rangeClosed(1, size).mapToObj(i -> "第" + i + "点").toArray(String[]::new)), ReviewFigures.NONE);
            assertTrue(prompts.size() <= 3, "份数");
            int next = 1;
            for (String p : prompts) {
                assertTrue(p.startsWith(ReviewFigures.contractFirst(CONTRACT)));
                var m = java.util.regex.Pattern.compile("现在只写第 (\\d+) 到第 (\\d+) 条").matcher(p);
                assertTrue(m.find());
                assertEquals(next, Integer.parseInt(m.group(1)));
                next = Integer.parseInt(m.group(2)) + 1;
            }
            assertEquals(size + 1, next);
        }
    }

    @Test
    @DisplayName("批注里写了、合同里没有的长编号由系统指出来；合同里断行的照样认得")
    void inventedCodes() {
        String contract = "统一社会信用代码：91310115MA1K\n3ABCDE，账号 6222000011112222";
        assertEquals(List.of("91310115MA1K3XXXX9"), ReviewListCheck.codesNotIn(contract, "首部写 91310115MA1K3XXXX9，账号 6222000011112222，2026 年"));
        assertTrue(ReviewListCheck.codesNotIn(contract, "代码 91310115MA1K3ABCDE 与附件不符").isEmpty());
        String prompt = ReviewListCheck.prompts("审一下，我方是乙方", contract, list("代码 91310115MA1K3XXXX9 不对", "乙"), ReviewFigures.NONE).get(0);
        assertTrue(prompt.contains("系统核对：合同原文里没有 91310115MA1K3XXXX9"));
        assertTrue(prompt.contains("审一下，我方是乙方") && prompt.contains("2. 挂在：原文乙"));
        assertFalse(prompt.contains("%"));
    }
}

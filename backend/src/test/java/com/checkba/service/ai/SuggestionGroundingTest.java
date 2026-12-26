// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2821：建议语里的名字、文件、金额都要有依据；认不准就丢。 */
class SuggestionGroundingTest {

    private static final String TALK = "请看衡川重工诉沐禾贸易的买卖合同，违约金每日0.05%，货款 1,250,000 元。陈律师代理原告，对方是李明。\n"
            + "I reviewed Harbor Point LLC v. Delgado for Ms. Okafor. The claim is $48,500 under the Supply Agreement.\n";
    private static final List<String> FILES = List.of("采购合同.docx", "Share Purchase Agreement.pdf");

    private static boolean ok(String suggestion) {
        return SuggestionGrounding.grounded(suggestion, TALK, "沐禾案卷\n", FILES, "");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "请根据王先生案卷宗，整理关键事实和争议焦点",
            "收到。请就信邦智能IPO问询函回复，先整理核心结论摘要，再附详细分析依据。",
            "结论：请根据《刑事审判排期表》准备张三案开庭材料清单。",
            "把李明华的证言整理成表格",
            "把王明案需要带的材料列出来",
            "确保方向前的证言完全一致",
            "带上张三的合同",
            "把信邦智能的条款加进去",
            "请陈女士补充证据",
            "核对沐禾贸易诉衡川重工的管辖条款",
            "按0.1%重新计算违约金",
            "按0.5%重新计算违约金",
            "把货款改为125000元",
            "把货款改为五十万元",
            "审查租赁合同.docx的付款条款",
            "审查新采购合同.docx的付款条款",
            "向律师说明华为的违约责任",
            "总结北京法院的裁判观点",
    })
    void chineseDropped(String suggestion) {
        assertFalse(ok(suggestion), suggestion);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Summarize the key issues in the Chen v. Riverstone matter",
            "Draft a chronology for the Riverstone matter",
            "Draft a chronology for the riverstone matter",
            "Prepare questions for Mr. Whitfield",
            "Review Chen's employment agreement",
            "Compare Delgado v. Harbor Point LLC with similar cases",
            "Recalculate the claim at $58,500",
            "Recalculate the claim at $8,500",
            "Check the 7% interest rate",
            "Review Loan Agreement.pdf for termination rights",
            "Chen contract: list the risks",
            "Summarize the Loan Agreement",
            "Draft a demand for five million dollars",
    })
    void englishDropped(String suggestion) {
        assertFalse(ok(suggestion), suggestion);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "帮我总结这份文件的要点",
            "把下次开庭需要带的材料清单列出来",
            "列出需要带去法院的文件清单",
            "把引用旧编号的地方再核对一遍，确保完全一致",
            "把违约金条款加进去，改成对我方有利的方向",
            "请逐条列出修改建议。",
            "把开庭要用的材料清单列出来",
            "列出合同里的风险点，并按严重程度排序",
            "起草一份答辩状，重点反驳违约责任",
            "把付款条款改成对我方有利的表述",
            "整理证据目录，标明每份证据的证明目的",
            "分析对方可能提出的抗辩理由",
            "整理衡川重工诉沐禾贸易的争议焦点",
            "整理沐禾案的时间线",
            "按 0.05% 重新计算违约金",
            "核对货款1250000元的付款凭证",
            "审查采购合同.docx的付款条款",
            "列出陈律师需要准备的证据清单",
            "把李明的陈述与证据逐项比对",
    })
    void chineseKept(String suggestion) {
        assertTrue(ok(suggestion), suggestion);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Summarize the key points of this document",
            "List the risks in this contract and rank them by severity",
            "Draft a reply to the other party's counsel",
            "Compare the two versions and highlight the differences",
            "What are the strongest arguments against this claim?",
            "Prepare a list of questions for the client",
            "Turn this into a one-page PDF summary",
            "Now draft the notice of termination",
            "Summarize Harbor Point LLC vs. Delgado for the client",
            "Prepare questions for Ms. Okafor",
            "Check how the $48,500 was calculated",
            "Review Share Purchase Agreement.pdf for termination rights",
            "Review the Supply Agreement for missing clauses",
    })
    void englishKept(String suggestion) {
        assertTrue(ok(suggestion), suggestion);
    }

    /** 没有任何依据时，常见的通用建议大多仍放行（词表够不够用）。 */
    @Test void mostGenericSuggestionsPassWithoutAnyEvidence() {
        var generic = List.of("帮我总结这份文件的要点", "把这份合同的风险点按高中低排序列成表格", "针对违约责任条款，给出三种修改方案并说明利弊",
                "根据以上分析起草一份律师函", "请把上述结论整理成给客户的汇报邮件", "列出还需要对方补充的材料清单", "检查合同中前后不一致的条款",
                "把争议焦点逐一对应到证据", "起草质证意见，逐项说明真实性、合法性和关联性", "比较两个版本的差异并标出重要改动", "把付款条款改得更有利于我方",
                "查找支持我方主张的类案和法条", "請把上述分析整理成一份備忘錄", "請列出需要對方補充的資料清單", "计算逾期利息并列出计算过程",
                "Summarize the main obligations of each party", "Turn the analysis above into an email to the client", "Draft a response to the strongest counterargument",
                "Flag any clauses that are missing or unusual", "Create a timeline of the key events", "Suggest edits to make the indemnity mutual",
                "Which documents do we still need from the other side?", "Rewrite this clause in plain language", "Can you compare this with the previous version?",
                "分析对方违约是否构成根本违约", "评估申请财产保全的必要性和风险", "比较三种和解方案的利弊", "请检查定义条款与正文用词是否一致", "计算延期交付的违约责任",
                "What remedies are available if the tenant defaults?", "Review the non-compete clause for enforceability", "Check whether the governing law and venue provisions conflict",
                "Find inconsistencies between the witness statements", "Suggest three ways to reduce our exposure");
        var dropped = generic.stream().filter(s -> !SuggestionGrounding.grounded(s, "", "", List.of(), "")).toList();
        assertTrue(dropped.size() <= 2, dropped.toString());
    }

    /** 没有案件、没有对话依据时只放行通用的。 */
    @Test void withNothingToCheckAgainstOnlyGenericOnesPass() {
        for (String s : List.of("根据王先生案卷宗整理时间线", "Summarize the Chen v. Riverstone matter", "整理信邦智能的问询回复", "准备张三案的开庭材料"))
            assertFalse(SuggestionGrounding.grounded(s, "", "", List.of(), ""), s);
        assertTrue(SuggestionGrounding.grounded("帮我总结这份文件的要点", "", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("Summarize the key points of this document", "", "", List.of(), ""));
    }

    @Test void theSameFourPassOnceTheNamesAreReallyThere() {
        assertTrue(SuggestionGrounding.grounded("根据王先生案卷宗整理时间线", "王先生案的材料都在这里", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("Summarize the Chen v. Riverstone matter", "", "Chen v Riverstone\n", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("整理信邦智能的问询回复", "信邦智能收到了问询函", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("准备张三案的开庭材料", "", "张三案\n", List.of(), ""));
    }

    /** 真有的名字：后面接着什么话都算出现过；文件名与带数字的不分大小写、全半角。只有可能没写完的人名才算没出现。 */
    @Test void aRealNameCountsWhateverFollowsIt() {
        assertTrue(SuggestionGrounding.grounded("检查海晟贸易的违约", "卖方海晟贸易迟迟不发货", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("给罗总写进展汇报", "罗总想知道案子到哪一步了", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("检查杜文斌诉启明置业案的事实", "", "杜文斌诉启明置业商品房预售合同纠纷", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("对比股东协议V3与公司章程的内容", "", "", List.of("股东协议v3.docx", "公司章程.docx"), ""));
        assertTrue(SuggestionGrounding.grounded("Fix the numbering in consulting agreement_final.docx", "", "", List.of("Consulting Agreement_Final.docx"), ""));
        assertTrue(SuggestionGrounding.grounded("核对付款回单（２）.PDF", "", "", List.of("付款回单(2).pdf"), ""));
        assertFalse(SuggestionGrounding.grounded("整理李明的证言", "李明华迟迟不到庭", "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("整理欧阳明的证言", "欧阳明华迟迟不到庭", "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("给方总写进展汇报", "对方总想拖延", "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("对比股东协议V4与公司章程的内容", "", "", List.of("股东协议v3.docx", "公司章程.docx"), ""));
    }

    /** 数字要整个对上，单位也要对。 */
    @Test void figuresMatchWhole() {
        assertFalse(SuggestionGrounding.grounded("按5计算", "利率5%", "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("按5%计算", "利率15%", "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("核对5000美元的付款", "已付5000元", "", List.of(), ""));
        assertTrue(SuggestionGrounding.grounded("核对５０００元的付款", "已付 5,000 元", "", List.of(), ""));
    }

    /** dev-board#2793：撤回前说过的数字，只有当前文档里还有才算数。 */
    @Test void whatWasSaidBeforeAWithdrawalCountsOnlyIfTheDocumentStillHasIt() {
        String before = "已把违约金由每日0.05%改为每日0.1%", now = "违约金按每日0.05%计算；0.1%的修改已被拒绝";
        assertFalse(SuggestionGrounding.grounded("用0.1%重新计算违约金", now, "合同约定违约金每日0.05%", List.of(), before));
        assertTrue(SuggestionGrounding.grounded("用0.05%重新计算违约金", now, "合同约定违约金每日0.05%", List.of(), before));
        assertFalse(SuggestionGrounding.grounded("用0.05%重新计算违约金", now, "", List.of(), before));
    }

    /** 英文以外：小写词不查词表（没有词表），大写的名词、没有大小写的文字没出现过就丢。 */
    @Test void otherLanguages() {
        assertTrue(SuggestionGrounding.grounded("Liste die Beweise auf", "Welche Beweise gibt es?", "", List.of(), "", false));
        assertFalse(SuggestionGrounding.grounded("Prüfe den Vertrag von Schneider", "Der Vertrag liegt vor", "", List.of(), "", false));
        assertFalse(SuggestionGrounding.grounded("김민수 계약서를 요약해 주세요", "계약서를 검토해 주세요", "", List.of(), "", false));
        assertFalse(SuggestionGrounding.grounded("サクラ商事の契約書を確認して", "契約書を確認", "", List.of(), "", false));
    }

    /** 另外编的一批，复核者的探针里没有的写法。 */
    @Test void namesNotInTheEvidenceAreDroppedEvenWhenPartsOfThemAre() {
        String talk = "对方是上海宏图建材有限公司，联系人周敏，合同总价80万元。原告代理人为北京天元律师事务所的赵磊律师。";
        var kept = Stream.of("请联系周敏华确认", "请联系张敏确认", "请赵律师说明", "起草给宏图科技的函", "起草给宏图集团的函", "整理上海宏大公司的欠款", "请天元公司回函",
                "请北京律师事务所出具意见", "按800万元计算", "按8万元计算", "询问赵磊明的意见", "请安排王经理对接", "向中国银行调取流水", "请大成律师事务所出具意见", "核对武汉项目的发票",
                "催促小刘提交材料", "联系老王确认", "通知阿里准备材料", "Draft an email to sarah about closing", "Prepare the smith file", "Ask counsel at kirkland for comments")
                .filter(s -> SuggestionGrounding.grounded(s, talk, "", List.of(), "")).toList();
        assertEquals(List.of(), kept);
        var dropped = Stream.of("起草给上海宏图建材有限公司的催款函", "请联系周敏确认付款时间", "整理赵磊律师的代理意见", "按80万元计算违约金")
                .filter(s -> !SuggestionGrounding.grounded(s, talk, "", List.of(), "")).toList();
        assertEquals(List.of(), dropped);
    }

    /** 依据再长也只看 20 万字符；超时按没有依据丢，不会卡住。 */
    @Test void boundedInTimeAndLength() {
        String huge = "aaaaaaaaab合同违约金0.05%，".repeat(200_000);
        String longest = "整理衡川沐禾的买卖".repeat(30).substring(0, 240);
        assertTimeout(Duration.ofSeconds(3), () -> {
            SuggestionGrounding.grounded(longest, huge, huge, List.of(), "");
            SuggestionGrounding.grounded("a".repeat(240), "a".repeat(400_000), "a".repeat(400_000), List.of(), "");
            SuggestionGrounding.grounded("A".repeat(240), "A".repeat(400_000), "A".repeat(400_000), List.of(), "");
            SuggestionGrounding.grounded("1.".repeat(120), "1.".repeat(200_000), "", List.of(), "");
        });
        assertFalse(SuggestionGrounding.grounded("整理宏远的合同", "宏远" + "合同".repeat(SuggestionGrounding.MAX_SCAN), "", List.of(), ""));
        assertFalse(SuggestionGrounding.grounded("总结要点", "", "", List.of(), "x".repeat(SuggestionGrounding.MAX_SCAN + 1)));
        long usual = SuggestionGrounding.budgetMillis;
        SuggestionGrounding.budgetMillis = -1;
        try {
            assertFalse(SuggestionGrounding.grounded("整理沐禾的合同", "沐禾的合同", "", List.of(), ""));
        } finally {
            SuggestionGrounding.budgetMillis = usual;
        }
    }
}

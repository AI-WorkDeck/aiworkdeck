// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.writing;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import com.checkba.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import java.util.*;
import static com.checkba.service.writing.WritingContextService.*;
import static com.checkba.service.writing.WritingTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2871: the program's own checks dropped correct Chinese text before any review. */
class AutomaticWritingRulesTest {
    private static final String PLAN = "本所将于2027年1月11日与公司财务负责人开会，核对关联方往来余额。";

    private static boolean grounded(String source, String before, String text, String after) {
        Fact fact = new Fact("F1", "NARRATIVE", "", source, "", "DOCUMENT_STATES", "active-document", source);
        return AutomaticWritingProfile.grounded(new Context("auto", "项目周报", "", before, after, "", ""), List.of(fact),
                new Advice(text, "sentence", List.of("F1"), List.of("active-document"), ""));
    }

    @ParameterizedTest @ValueSource(strings = {"下一步，", "接下来，", "此外，", "另外，"})
    void aFixedLeadInDoesNotHideAnExactlySupportedClause(String leadIn) {
        assertTrue(grounded(PLAN, leadIn + "本所将于2027年1月11日", "与公司财务负责人开会，核对关联方往来余额。", ""));
        assertTrue(grounded("已完成调取。\n" + PLAN, "调取完毕。" + leadIn + "本所将于2027年1月11日", "与公司财务负责人开会，核对关联方往来余额。", ""));
    }

    @ParameterizedTest @CsvSource(delimiter = '|', value = {
            "下一步，本所将于2027年1月12日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，本所将于2028年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，闻溪科技将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，本所将于2027年1月11日 | 与公司项目负责人开会，核对关联方往来余额。",
            "下周，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "如董事会批准，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "本所下一步，将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，此外，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。"})
    void aLeadInNeverExcusesADifferentClause(String before, String text) {
        assertFalse(grounded(PLAN, before, text, ""));
    }

    @Test void aLeadInNeverExcusesADifferentAmountOrPartyInAnObligation() {
        String source = "乙方应当于验收后支付人民币48000元。";
        assertTrue(grounded(source, "此外，乙方应当于验收后", "支付人民币48000元。", ""));
        assertFalse(grounded(source, "此外，甲方应当于验收后", "支付人民币48000元。", ""));
        assertFalse(grounded(source, "此外，乙方应当于验收后", "支付人民币58000元。", ""));
        assertFalse(grounded(source, "此外，乙方应当于验收后支付人民币58000元，即", "支付人民币48000元。", ""));
    }

    @Test void aLeadInNeverHidesAConditionInTheSource() {
        assertFalse(grounded("如董事会批准，本所将于2027年1月11日开会。", "下一步，本所将于2027年1月11日", "开会。", ""));
        assertFalse(grounded("除甲方书面同意外，乙方应当按期交付。", "此外，乙方应当", "按期交付。", ""));
    }

    // The recorded clause has no other obligation word and does not stand in the source word for word.
    @ParameterizedTest @ValueSource(strings = {
            "与公司财务负责人开会。", "拜访项目负责人。", "名单包括财务负责人、项目负责人。", "联系财务负责人"})
    void aRoleHolderIsNotAnObligation(String text) {
        assertTrue(grounded("本周拜访了公司的有关人员。", "本周", text, ""));
    }

    @ParameterizedTest @ValueSource(strings = {
            "由乙方负责人员培训。", "甲方负责人工费用。", "乙方财务负责人员培训。", "甲方项目负责人工费用。", "乙方财务负责人身保险费用。",
            "乙方财务负责人寿保险费用。", "甲方项目负责人力调配。", "乙方项目负责人才招聘。", "由乙方负责人。", "乙方负责人开会。",
            "乙方负责施工。", "财务负责付款。", "与财务负责人开会，由乙方负责施工。", "与财务负责人开会，费用由甲方承担。"})
    void anObligationOrAnUnclearReadingStillNeedsTheExactClause(String text) {
        assertFalse(grounded("本周讨论了培训、费用与施工安排。", "本周", text, ""));
    }

    @ParameterizedTest @ValueSource(strings = {"员培训。", "工费用。", "寿保险费用。"})
    void theTextAfterTheCursorDecidesAnUnfinishedRole(String after) {
        assertFalse(grounded("本周讨论了安排。", "本周乙方", "项目负责人", after));
        assertTrue(grounded("本周讨论了安排。", "本周联系", "项目负责人", "。"));
    }

    private static WritingContextService contexts() {
        ProjectFileRepository files = mock(ProjectFileRepository.class); ProjectVariableRepository variables = mock(ProjectVariableRepository.class);
        ProjectMemberService members = mock(ProjectMemberService.class); ProjectFile file = new ProjectFile();
        file.setId(100L); file.setProjectId(10L); file.setName("合成文书.docx");
        when(files.findById(100L)).thenReturn(Optional.of(file)); when(variables.findByProjectIdAndName(any(), any())).thenReturn(Optional.empty());
        when(members.hasWritePermission(any(), any())).thenReturn(true); when(members.hasReadPermission(any(), any())).thenReturn(true);
        return new WritingContextService(files, variables, mock(DocumentTextService.class), members,
                List.of(new LitigationWritingProfile(), new ContractWritingProfile(), new DiligenceWritingProfile()));
    }
    private static Snapshot capture(String title) {
        String body = "2026年3月1日，汀舟文化与栖岭物业签订商铺租赁合同，租期三年，月租金人民币48000元。\n小结：双方约定的月租金为";
        return contexts().capture(1L, 10L, new Request(100L, "r1", body, "小结：双方约定的月租金为", "", "", title, "", "auto", List.of()));
    }

    @ParameterizedTest @ValueSource(strings = {"租赁合同履行情况报告", "租赁合同履行情况报告.docx", "服务协议执行周报", "合同管理月报", "采购合同审查意见书"})
    void aReportAboutAContractKeepsItsOrdinaryParagraphsAsSources(String title) {
        Snapshot snapshot = capture(title);
        assertNull(snapshot.profile(), "the automatic mode then uses the general profile");
        assertFalse(new AutomaticWritingProfile().facts(snapshot.context(), snapshot.sources()).isEmpty(), "an ordinary paragraph is a usable source");
    }

    @ParameterizedTest @ValueSource(strings = {"采购合同", "采购合同.docx", "合同补充协议", "合同补充备忘录", "合作协议备忘录", "报告编制服务合同", "意见书起草协议",
            "采购合同及验收报告", "采购合同附件一验收报告", "采购合同（验收报告）", "采购合同、验收报告", "采购合同-验收报告", "采购合同 验收报告", "合同履行情况说明", "合同履行报告制度"})
    void aContractStaysAContract(String title) {
        assertEquals("contract", capture(title).profile().id());
    }

    @Test void anExplicitContractTypeWinsOverAReportTitle() {
        assertEquals(100, new ContractWritingProfile().score(new Context("contract", "租赁合同履行情况报告", "", "", "", "", ""), List.of()));
    }
}

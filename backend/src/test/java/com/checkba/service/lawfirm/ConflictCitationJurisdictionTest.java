// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.lawfirm;

import com.checkba.model.entity.lawfirm.LawFirmMatterIntake;
import com.checkba.service.AppLanguageScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** dev-board#2016：利冲「法规依据」随律所法域给出，美国事项不能引全国律协。 */
class ConflictCitationJurisdictionTest {

    private final LawFirmConflictEngine engine = new LawFirmConflictEngine(new ObjectMapper());

    private LawFirmMatterIntake candidate(String jurisdiction) {
        return LawFirmMatterIntake.builder()
                .clientName("Acme Robotics Inc.").counterpartyName("Globex Corporation")
                .practiceArea("LITIGATION").feeMode("FIXED").jurisdiction(jurisdiction).build();
    }

    /** 在办案件：Globex 是本所客户，对方是 Acme —— 新案正好反过来（R1 直接对抗）。 */
    private final LawFirmMatterIntake existing = LawFirmMatterIntake.builder()
            .id(1L).intakeNo("LF-1").title("Globex v. Acme").status("APPROVED_FILED")
            .clientName("Globex Corporation").counterpartyName("Acme Robotics Inc.")
            .practiceArea("LITIGATION").feeMode("FIXED").build();

    private LawFirmConflictEngine.ConflictCheckResult clear(String lang, String jurisdiction) {
        return AppLanguageScope.call(lang, () -> engine.evaluateConflict(candidate(jurisdiction), List.of(), List.of(), Map.of()));
    }

    private LawFirmConflictEngine.ConflictCheckResult hit(String lang, String jurisdiction) {
        return AppLanguageScope.call(lang, () -> engine.evaluateConflict(candidate(jurisdiction), List.of(existing), List.of(), Map.of()));
    }

    @Test
    void englishUiWithoutJurisdictionDoesNotCitePrcRules() {
        // 卡片原样：英文界面、美国事项、插件没传法域 —— 曾显示「ACLA Code of Conduct for Lawyers art. 50」
        String summary = clear("en-US", null).getSummary();
        assertThat(summary).startsWith("Conflict check: ").doesNotContain("ACLA").doesNotContain("PRC");
        assertThat(hit("en-US", null).getHits().get(0).getStatutoryCitation())
                .doesNotContain("ACLA").contains("jurisdiction");
    }

    @Test
    void usJurisdictionShowsNoAbaTextWhileTheDraftIsUnapproved() {
        // DRAFT flag (dev-board#2016): until Legal Desk and the owner approve the ABA wording, a US matter gets the
        // neutral wording plus the state note, never the draft ABA citations.
        assertThat(ConflictCitations.US_CITATIONS_APPROVED).isFalse();
        assertThat(clear("en-US", "US").getSummary()).startsWith("Conflict check: ").doesNotContain("ABA").doesNotContain("ACLA");
        LawFirmConflictEngine.ConflictCheckResult r = hit("en-US", "us-ny");
        assertThat(r.getPrimaryRuleCode()).isEqualTo("R1_DIRECT_ADVERSARY");
        assertThat(r.getHits().get(0).getStatutoryCitation())
                .startsWith("Current-client conflict rules of your jurisdiction").contains("NY rule")
                .doesNotContain("ABA").doesNotContain("Model Rule").doesNotContain("ACLA");
        assertThat(r.getSummary()).doesNotContain("ABA").doesNotContain("Model Rule");
        // 英文界面的摘要不能夹中文规则名
        assertThat(r.getSummary()).contains("Direct conflict between the two sides").doesNotContain("同一或关联争议");
        assertThat(r.getHits().get(0).getActionRequired()).startsWith("Do not open the matter");
        assertThat(hit("zh-CN", "US").getHits().get(0).getStatutoryCitation()).doesNotContain("美国律师协会").doesNotContain("全国律协");
    }

    @Test
    void ruleCodesStayOutOfTheTextAndEveryHitHasALocalizedReason() {
        for (String lang : List.of("zh-CN", "en-US")) {
            LawFirmConflictEngine.ConflictCheckResult none = clear(lang, null), some = hit(lang, null);
            assertThat(none.getPrimaryRuleCode()).isEqualTo("G0_CLEAR");
            assertThat(some.getPrimaryRuleCode()).isEqualTo("R1_DIRECT_ADVERSARY");
            LawFirmConflictEngine.ConflictHit h = some.getHits().get(0);
            assertThat(h.getRuleCode()).isEqualTo("R1_DIRECT_ADVERSARY");
            for (String text : List.of(none.getSummary(), some.getSummary(), h.getReason(), h.getDescription(), h.getRuleTitle(), h.getStatutoryCitation())) {
                assertThat(text).doesNotContainPattern("[A-Z]\\d_|【");
            }
        }
        assertThat(AppLanguageScope.call("en-US", () -> hit("en-US", null).getHits().get(0).getReason()))
                .isEqualTo("Direct conflict between the two sides of the same or a related dispute — Globex v. Acme (party: Globex Corporation / Acme Robotics Inc.)");
        assertThat(AppLanguageScope.call("zh-CN", () -> hit("zh-CN", null).getHits().get(0).getReason()))
                .startsWith("同一或关联争议双方直接利益冲突 — Globex v. Acme（命中主体：");
    }

    @Test
    void codesInOldRecordsAreTakenOffForDisplay() {
        assertThat(ConflictCitations.withoutRuleCode("【G0_CLEAR】未发现利益冲突。")).isEqualTo("未发现利益冲突。");
        assertThat(ConflictCitations.withoutRuleCode("【RED · R2_RETAINER_ADVERSARY】共命中 1 项")).isEqualTo("共命中 1 项");
        assertThat(ConflictCitations.withoutRuleCode("Y1_EXISTING_CLIENT_OTHER_MATTER - 第五十一条")).isEqualTo("第五十一条");
        assertThat(ConflictCitations.ruleCodeOf("Y1_EXISTING_CLIENT_OTHER_MATTER - 第五十一条")).isEqualTo("Y1_EXISTING_CLIENT_OTHER_MATTER");
        // 没有码的文字原样返回，正文里的书名号括注不动
        assertThat(ConflictCitations.withoutRuleCode("【示例】正文")).isEqualTo("【示例】正文");
        assertThat(ConflictCitations.ruleCodeOf("第五十一条")).isNull();
        assertThat(ConflictCitations.withoutRuleCode(null)).isNull();
    }

    @Test
    void draftAbaTextIsKeptForReview() {
        // The draft stays in code for review; it is only shown once US_CITATIONS_APPROVED is true.
        assertThat(AppLanguageScope.call("en-US", () -> ConflictCitations.us(ConflictCitations.Rule.R1_DIRECT)))
                .contains("ABA Model Rules of Professional Conduct 1.7(a)(1)");
    }

    @Test
    void prcStaysOnAclaInChineseAndEnglish() {
        assertThat(clear("zh-CN", null).getSummary()).contains("全国律协《律师执业行为规范》第五十条");
        assertThat(hit("zh-CN", null).getHits().get(0).getStatutoryCitation()).contains("《中华人民共和国律师法》第三十九条第一款");
        assertThat(clear("en-US", "CN").getSummary()).contains("ACLA Code of Conduct for Lawyers art. 50");
        assertThat(hit("en-US", "PRC").getHits().get(0).getStatutoryCitation()).contains("PRC Lawyers Law art. 39(1)");
    }

    @Test
    void otherJurisdictionIsNeutral() {
        assertThat(clear("zh-CN", "SG").getSummary()).doesNotContain("全国律协").doesNotContain("ABA");
        assertThat(hit("en-US", "UK").getHits().get(0).getStatutoryCitation())
                .doesNotContain("ACLA").doesNotContain("ABA").contains("jurisdiction");
    }
}

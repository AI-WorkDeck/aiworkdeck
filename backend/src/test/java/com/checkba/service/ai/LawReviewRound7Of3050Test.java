// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PR #2924 第七轮（dev-board#3050，Kimi 复核 34dbfced1f）：每一项用复核给出的原输入，另加一个变体。
 */
@DisplayName("#3050 第七轮：所查那一条自己的正文、阿拉伯条号的摘要、引出下文的省略号、长段里的案情、抬头空行后的查无、更正里的引文、前者和后者")
class LawReviewRound7Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_584 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}";
    private static final String ARGS_9999 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}";
    private static final String ARGS_47 = "{\"title\":\"中华人民共和国劳动合同法\",\"number\":\"第四十七条\"}";
    private static final String A584 = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
    private static final String A585 = "按《民法典》第585条可以请求酌减。";
    private static final String CASE = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。";

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    private static LawSourceDownPolicy offeredNeverCalled() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        return p;
    }

    private static void assertNamedUnverified(LawSourceDownPolicy p, String answer, String article) {
        String reminder = p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertTrue((reminder != null && reminder.contains(article)) || (notice != null && notice.contains(article) && notice.contains("未核实")),
                "reminder=" + reminder + " notice=" + notice);
    }

    private static boolean backed(String answer, LegalSourceCheck.Doc doc) {
        var item = LegalSourceCheck.find(answer).get(0);
        return LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(doc)), Map.of());
    }

    // ---------- B1.1 ----------

    @Test
    @DisplayName("B1.1：查 584 回来 584 的标题加 585 的正文：584 不算查到")
    void theRequestedArticleNeedsItsOwnText() {
        for (String[] c : new String[][]{
                {ARGS_584, "第五百八十四条\n第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。"},
                {"{\"title\":\"中华人民共和国民法典\",\"number\":\"第五百八十四条\"}",
                        "第五百八十四条（现行有效）\n施行日期：2021-01-01\n第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。"}}) {
            assertNull(LegalSourceCheck.fromDatabase("get_law_article", c[0], c[1]), c[1]);
            LawSourceDownPolicy p = offeredNeverCalled();
            p.noteResult("get_law_article", c[0], true, c[1]);
            assertNamedUnverified(p, A584, "584");
        }
    }

    @Test
    @DisplayName("B1.1 对照：584 自己的正文在，后面跟着 585 的也照样算 584")
    void theRequestedArticleWithItsTextCounts() {
        // #2924 r11 BLOCKING 1：回执带法名才算出处，输入补上法名抬头，断言不变
        String output = "《中华人民共和国民法典》第五百八十四条 当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失。\n"
                + "第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        var doc = LegalSourceCheck.fromDatabase("get_law_article", ARGS_584, output);
        assertNotNull(doc);
        assertTrue(backed(A584, doc));
    }

    // ---------- B1.2 ----------

    @Test
    @DisplayName("B1.2：law_search 回来阿拉伯条号加一句摘要：不算查到条文")
    void anArabicNumberedSummaryIsNotTheProvision() {
        for (String[] c : new String[][]{
                {"《民法典》第585条 损失赔偿范围包括直接损失和可得利益。", A585, "585"},
                {"《民法典》第584条：损失赔偿额以实际损失为限。", A584, "584"}}) {
            var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约\"}", c[0]);
            assertTrue(doc == null || doc.articles().isEmpty(), c[0] + " -> " + doc);
            LawSourceDownPolicy p = offeredNeverCalled();
            p.noteResult("law_search", "{\"query\":\"违约\"}", true, c[0]);
            assertNamedUnverified(p, c[1], c[2]);
        }
    }

    @Test
    @DisplayName("B1.2 对照：阿拉伯条号后面是真条文措辞的照样算")
    void anArabicNumberedProvisionWithWordingCounts() {
        // 输入改成法宝检索真实回执的逐条记录形状（search_article.raw）：检索结果里的自由文本条文不算出处（#3050 第八轮 B2）
        var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约金\"}",
                "{\n  \"gid\": \"x\",\n  \"law_title\": \"中华人民共和国民法典\",\n  \"article_content\": \"第585条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。\","
                        + "\n  \"article_number\": \"585.0\",\n  \"article_label\": \"第五百八十五条\"\n}");
        assertNotNull(doc);
        assertTrue(doc.articles().contains("585"), doc.toString());
    }

    // ---------- B1.3 ----------

    @Test
    @DisplayName("B1.3：「第四十七条 关于经济补偿，具体内容如下……」是在引出下文，不是条文节选")
    void aLeadInEndingInAnEllipsisIsNotTheProvision() {
        for (String output : List.of("《劳动合同法》第四十七条 关于经济补偿，具体内容如下……",
                "《劳动合同法》第四十七条 有关经济补偿的计算，详见以下内容……")) {
            assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_47, output), output);
        }
        // 真正节选到半句的仍算
        var doc = LegalSourceCheck.fromDatabase("get_law_article", ARGS_47,
                "《劳动合同法》第四十七条：经济补偿按劳动者在本单位工作的年限，每满一年支付一个月工资的标准向劳动者支付……");
        assertTrue(doc != null && doc.articles().contains("47"), String.valueOf(doc));
    }

    // ---------- B2 ----------

    @Test
    @DisplayName("B2：长段案情后「第584条 本案可以请求赔偿损失，请结合上述事实分析」：不算贴了条文")
    void caseTalkAfterTheNumberIsNotAPastedProvision() {
        for (String tail : List.of("\n《民法典》第584条 本案可以请求赔偿损失，请结合上述事实分析。",
                "\n《民法典》第584条 我方可以主张赔偿全部损失，帮我写一段意见，不要超过三百字。")) {
            String said = CASE.repeat(20) + tail;
            var item = LegalSourceCheck.find(A584).get(0);
            assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(LegalSourceCheck.fromUser(said))), Map.of()), tail);
            LawSourceDownPolicy p = offeredNeverCalled();
            p.noteUserText(said);
            assertNamedUnverified(p, A584, "584");
        }
    }

    @Test
    @DisplayName("B2 对照（第八轮复核 BLOCKING 3 起反转）：长段材料里条号后面紧跟条文正文的，也标未核实")
    void aPastedProvisionIsUnverified() {
        String said = CASE.repeat(20)
                + "\n《民法典》第584条 当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失。";
        var item = LegalSourceCheck.find(A584).get(0);
        // 第八轮复核 BLOCKING 3：分不出律师贴的是原文还是概括、主张，条文一律不算出处
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(LegalSourceCheck.fromUser(said))), Map.of()));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(said);
        // 与正式收尾一样先过提醒、再出说明（第八轮复核 BLOCKING 3）
        assertNamedUnverified(p, A584, "584");
    }

    // ---------- B3 ----------

    @Test
    @DisplayName("B3：抬头、空行之后才是标题，再说未找到，后面一大段诊断：算没查到")
    void notFoundAfterAHeaderAndABlankLine() {
        for (String output : List.of(
                "【北大法宝单条法规查询结果】\n\n《中华人民共和国民法典》第9999条\n未找到该条文。\n" + "检索诊断说明如下。".repeat(50),
                "【北大法宝单条法规查询结果】\n检索时间：2026-12-30\n\n《中华人民共和国民法典》第9999条：查无此条。\n" + "检索诊断说明如下。".repeat(50))) {
            assertTrue(output.length() >= 400);
            assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999, output), output.substring(0, 60));
            LawSourceDownPolicy p = offeredNeverCalled();
            p.noteResult("get_law_article", ARGS_9999, true, output);
            assertFalse(p.hasLawLookupSucceeded(), output.substring(0, 60));
        }
    }

    @Test
    @DisplayName("B3 对照：抬头、空行之后是真条文、后文很长的，照样算查到")
    void aFoundArticleAfterAHeaderStillCounts() {
        String output = "【北大法宝单条法规查询结果】\n\n《中华人民共和国民法典》第一千零八十二条\n"
                + "女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚。\n" + "（条文说明：本条沿用原婚姻法规定。）".repeat(30);
        assertNotNull(LegalSourceCheck.fromDatabase("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", output));
    }

    // ---------- B4 ----------

    @Test
    @DisplayName("B4：更正只写「第585条原文未核实」：没写条号的引文仍点名")
    void anArticleNumberedMarkDoesNotCoverTheUnnumberedQuote() {
        String original = "根据《民法典》：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”\n"
                + "按《民法典》第585条，可以请求酌减。\n经核实。";
        for (String correction : List.of("《民法典》第585条原文未核实。", "所引《民法典》第585条的原文未核实，请核对。")) {
            LawSourceDownPolicy p = offeredNeverCalled();
            assertNotNull(p.finalAnswerReminder(original));
            String notice = p.finalNotice(correction);
            assertNotNull(notice, correction);
            assertTrue(notice.contains("所引条文"), notice);
        }
        // 对照：不写条号、指明所引条文的仍算标了
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNotNull(p.finalAnswerReminder(original));
        String notice = p.finalNotice("上面所引《民法典》条文原文未核实，第585条也未核实。");
        assertTrue(notice == null || !notice.contains("所引条文"), notice);
    }

    // ---------- SF1 ----------

    @Test
    @DisplayName("SF1：「（前者和后者均未核实）」两条都管")
    void formerAndLatterBothCovered() {
        for (String answer : List.of("《民法典》第584条与《民法典》第585条。（前者和后者均未核实）",
                "《民法典》第584条与《民法典》第585条。（后者与前者均待核实）")) {
            LawSourceDownPolicy p = offeredNeverCalled();
            assertNull(p.finalAnswerReminder(answer), answer);
            assertNull(p.finalNotice(answer), answer);
            assertTrue(LegalSourceCheck.find(answer).isEmpty(), answer);
        }
        // 对照：只写前者的仍只管第一条
        String answer = "《民法典》第584条与《民法典》第585条。（前者未核实）";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertTrue(notice != null && notice.contains("585") && !notice.contains("584"), notice);
    }
}

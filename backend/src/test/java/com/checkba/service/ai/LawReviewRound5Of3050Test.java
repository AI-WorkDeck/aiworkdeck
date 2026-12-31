// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.LegalTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PR #2924 第五轮（dev-board#3050，Kimi 复核 c96467a0ea）：每一项都用复核给出的具体输入。
 */
@DisplayName("#3050 第五轮：长段提问不算贴条文、更正轮逐条看、只认查到正文、同句两条、长回执查无、冒号引文")
class LawReviewRound5Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_584 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}";
    private static final String ARGS_585 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
    private static final String ARGS_1082 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}";
    private static final String ARGS_9999 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}";
    private static final String TWO_ARTICLES = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。\n按《民法典》第585条，可以请求酌减。";

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    private static LawSourceDownPolicy offeredNeverCalled() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        return p;
    }

    private static LawSourceDownPolicy sourceDown() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_584, false, "Error: 北大法宝法源暂时不可用 " + LegalTools.VENDOR_UNAVAILABLE_MARKER);
        return p;
    }

    // ---------- BLOCKING 4 ----------

    @Test
    @DisplayName("B4：一大段案情加一个提问（超过 500 字）不算贴了条文：引的条文照标未核实，不写「按您提供的文本」")
    void longCaseDescriptionWithAQuestionDoesNotExemptTheArticle() {
        String said = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。".repeat(20) + "请问《民法典》第584条是否适用？";
        assertTrue(said.length() > 500, "复核给的是 617 字：" + said.length());
        String answer = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(said);
        p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertNotNull(notice, "律师只是问了这一条，没有贴条文");
        assertTrue(notice.contains("584") && notice.contains("未核实"), notice);
        assertFalse(notice.contains("按您提供的文本"), notice);
    }

    @Test
    @DisplayName("B4：长段材料里条号单独一行、正文在下一行的，仍认作贴了条文（写「按您提供的文本」），第八轮复核起同时标未核实")
    void longPasteWithTheTextOnTheNextLineIsAttributedAndUnverified() {
        String said = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。".repeat(20)
                + "\n《民法典》第584条\n当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失。";
        String answer = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(said);
        assertNull(p.finalAnswerReminder(answer));
        String notice = p.finalNotice(answer);
        assertNotNull(notice);
        assertTrue(notice.contains("按您提供的文本"), notice);
        // 第八轮复核 BLOCKING 3 起反转：律师贴的条文也标未核实
        assertTrue(notice.contains("未核实") && notice.contains("584"), notice);
    }

    // ---------- BLOCKING 2 ----------

    @Test
    @DisplayName("B2：更正轮只标了 585、没提 584：兜底仍点名 584")
    void correctionThatOnlyMarksOneArticleStillGetsTheOtherNamed() {
        LawSourceDownPolicy p = sourceDown();
        assertNotNull(p.finalAnswerReminder(TWO_ARTICLES), "法源不可用，两条都没标：补一轮");
        String notice = p.finalNotice("《民法典》第585条未核实。");
        assertNotNull(notice, "更正里没提 584，584 仍没标");
        assertTrue(notice.contains("584"), notice);
    }

    @Test
    @DisplayName("B2：585 因花费上限没去查，更正只写「未核实」没说原因：兜底补上花费上限的原因")
    void correctionWithoutTheSpendingCapReasonGetsTheReason() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_585, false, "法规检索本次不可用，已到花费上限。" + LegalTools.SPENDING_CAP_MARKER);
        String answer = "按《民法典》第585条，可以请求酌减。";
        String reminder = p.finalAnswerReminder(answer);
        assertNotNull(reminder);
        String notice = p.finalNotice("《民法典》第585条未核实。");
        assertNotNull(notice, "更正没说是花费上限，不能当作已说清");
        assertTrue(notice.contains("已到您设的花费上限"), notice);
    }

    // ---------- BLOCKING 1 ----------

    @Test
    @DisplayName("B1：查 584 回来的是 585 的正文：584 不算已核实")
    void getLawArticleReturningAnotherArticleDoesNotVerifyTheQueriedOne() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_584, true,
                "第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        String answer = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
        String reminder = p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertTrue((reminder != null && reminder.contains("584")) || (notice != null && notice.contains("584") && notice.contains("未核实")),
                "reminder=" + reminder + " notice=" + notice);
    }

    @Test
    @DisplayName("B1：检索结果只有一句「参见第五百八十五条」、没有条文正文：585 不算已核实")
    void searchResultThatOnlyNamesTheArticleDoesNotVerifyIt() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("law_search", "{\"query\":\"违约金 酌减\"}", true, "相关条款摘要：参见《中华人民共和国民法典》第五百八十五条。");
        String answer = "按《民法典》第585条可以请求酌减。";
        String reminder = p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertTrue((reminder != null && reminder.contains("585")) || (notice != null && notice.contains("585") && notice.contains("未核实")),
                "reminder=" + reminder + " notice=" + notice);
    }

    @Test
    @DisplayName("B1 对照：录下来的真实 1082 回执仍算查到；回执带法名抬头的单条结果也算；检索结果里的自由文本条文不算出处")
    void realRecordedArticleVerifiesButFreeTextSearchResultIsNotASource() throws Exception {
        String raw;
        try (var in = getClass().getResourceAsStream("/pkulaw/2026-11/get_article.raw")) {
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String text = cn.hutool.json.JSONUtil.parseObj(raw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_1082, true, text);
        String answer = "按《民法典》第1082条，女方在怀孕期间男方不得提出离婚。";
        assertNull(p.finalAnswerReminder(answer));
        assertNull(p.finalNotice(answer));

        LawSourceDownPolicy q = offeredNeverCalled();
        // #2924 r11 BLOCKING 1：回执带法名才算出处，输入补上法名抬头，断言不变
        q.noteResult("get_law_article", ARGS_585, true, "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        String a585 = "按《民法典》第585条可以请求酌减。";
        assertNull(q.finalAnswerReminder(a585));
        assertNull(q.finalNotice(a585));

        // 第八轮 B2 起反转：检索结果给的自由文本分不出原文和摘要，条文不算出处，标未核实（安全方向）
        LawSourceDownPolicy s = offeredNeverCalled();
        s.noteResult("law_search", "{\"query\":\"违约金\"}", true,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        String sr = s.finalAnswerReminder(a585), sn = s.finalNotice(a585);
        assertTrue((sr != null && sr.contains("585")) || (sn != null && sn.contains("585") && sn.contains("未核实")),
                "reminder=" + sr + " notice=" + sn);
    }

    // ---------- BLOCKING 6 ----------

    @Test
    @DisplayName("B6：同一句两条，「前者未核实」只管 584：585 仍点名（收尾说明与出处提醒两边）")
    void formerUnverifiedDoesNotCoverTheLatter() {
        String answer = "《民法典》第584条与《民法典》第585条，前者未核实。";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertNotNull(notice);
        assertTrue(notice.contains("585"), notice);
        assertFalse(notice.contains("584"), notice);

        var items = LegalSourceCheck.find(answer);
        assertTrue(items.stream().anyMatch(i -> "585".equals(i.article())), items.toString());
        assertTrue(items.stream().noneMatch(i -> "584".equals(i.article())), items.toString());
    }

    @Test
    @DisplayName("B6 对照：「两条均未核实」「以上条文未核实」管全部；只有一条时照旧")
    void bothOrAllStillCoversEveryArticle() {
        for (String answer : new String[]{
                "《民法典》第584条与《民法典》第585条，两条均未核实。",
                "《民法典》第584条与《民法典》第585条，以上条文未核实。",
                "按《民法典》第585条可以请求酌减（未核实）。"}) {
            LawSourceDownPolicy p = offeredNeverCalled();
            assertNull(p.finalAnswerReminder(answer), answer);
            assertNull(p.finalNotice(answer), answer);
            assertTrue(LegalSourceCheck.find(answer).isEmpty(), answer);
        }
    }

    // ---------- BLOCKING 5 ----------

    @Test
    @DisplayName("B5：长回执首行是标题、第二行说「未找到该条文」：算没查到")
    void longReceiptSayingNotFoundOnTheSecondLine() {
        String output = "【北大法宝单条法规查询结果】《中华人民共和国民法典》第9999条\n未找到该条文。\n" + "检索说明。".repeat(100);
        assertTrue(output.length() > 400, "长回执分支：" + output.length());
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999, output));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_9999, true, output);
        assertTrue(p.hasFailedArticles(), "9999 记为没查到");
        assertFalse(p.hasLawLookupSucceeded());
    }

    // ---------- BLOCKING 7 ----------

    @Test
    @DisplayName("B7：「根据《民法典》：“……”」没写「规定」也算引了条文原文")
    void colonQuotedProvisionIsMarked() {
        String answer = "根据《民法典》：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertNotNull(notice);
        assertTrue(notice.contains("民法典") && notice.contains("未核实"), notice);
    }

    // ---------- SHOULD-FIX 1 ----------

    @Test
    @DisplayName("SF1：「根据本合同的约定，第120条」「根据本合同（2026版），第120条」是合同条款")
    void contractClauseAfterACommaIsNotAStatute() {
        for (String answer : new String[]{
                "根据本合同的约定，第120条约定付款期限为30日。",
                "根据本合同（2026版），第120条约定付款期限为30日。"}) {
            LawSourceDownPolicy p = sourceDown();
            assertNull(p.finalAnswerReminder(answer), answer);
        }
    }

    // ---------- SHOULD-FIX 2 ----------

    @Test
    @DisplayName("SF2：「全部12处与法律有关的问题」不是在说用户材料：从严态下照标")
    void placesAboutLawAreNotDocumentMatter() {
        assertTrue(LawSourceDownPolicy.hasUnverifiedLegalClaim("经查询，全部12处与法律有关的问题的结论均不变。", true));
        assertFalse(LawSourceDownPolicy.hasUnverifiedLegalClaim("经查询，全部12处修改都已改好。", true), "对照：说改稿的不标");
    }
}

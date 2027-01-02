// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.LegalTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PR #2924 第六轮（dev-board#3050，Kimi 复核 181a4a13a8）：每一项都用复核给出的具体输入。
 */
@DisplayName("#3050 第六轮：查到的要有条文正文、长段提问不算出处、抬头在前的查无、句后括号、更正轮引文、改写残留")
class LawReviewRound6Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_584 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}";
    private static final String ARGS_9999 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}";
    private static final String A584 = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
    private static final String A585 = "按《民法典》第585条可以请求酌减。";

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

    private static void assertNamedUnverified(LawSourceDownPolicy p, String answer, String article) {
        String reminder = p.finalAnswerReminder(answer);
        String notice = p.finalNotice(answer);
        assertTrue((reminder != null && reminder.contains(article)) || (notice != null && notice.contains(article) && notice.contains("未核实")),
                "reminder=" + reminder + " notice=" + notice);
    }

    // ---------- BLOCKING 2 ----------

    @Test
    @DisplayName("B2：一大段案情加一句提问（617 字），律师的话不算第584条的出处")
    void aLongQuestionIsNotASourceForTheArticleItAsksAbout() {
        String said = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。".repeat(20) + "请问《民法典》第584条是否适用？";
        assertEquals(617, said.length());
        var doc = LegalSourceCheck.fromUser(said);
        var item = LegalSourceCheck.find(A584).get(0);
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(java.util.List.of(doc)), java.util.Map.of()), "只是问了这一条，没有贴条文：" + doc);
    }

    @Test
    @DisplayName("B2 对照（第八轮复核 BLOCKING 3 起反转）：长段材料里条号后面紧跟条文正文的，也不算出处")
    void aLongPasteWithTheProvisionTextIsNotASource() {
        String said = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。".repeat(20)
                + "\n《民法典》第584条 当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失。";
        var item = LegalSourceCheck.find(A584).get(0);
        // 第八轮复核 BLOCKING 3：分不出律师贴的是原文还是概括、主张，条文一律不算出处
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(java.util.List.of(LegalSourceCheck.fromUser(said))), java.util.Map.of()));
    }

    // ---------- BLOCKING 1 ----------

    @Test
    @DisplayName("B1：get_law_article 查 584 只回来「第五百八十四条」，没有条文：不算查到")
    void anArticleNumberWithoutTextIsNotFound() {
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_584, "第五百八十四条"));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_584, true, "第五百八十四条");
        assertNamedUnverified(p, A584, "584");
    }

    @Test
    @DisplayName("B1：检索结果是 20 字以上的摘要、不是条文原文：585 不算查到")
    void aSummaryIsNotTheProvision() {
        String output = "《中华人民共和国民法典》第五百八十五条 本条摘要称当事人可以请求酌减，但未附条文原文，具体内容仍需另查。";
        var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约金\"}", output);
        assertTrue(doc == null || doc.articles().isEmpty(), String.valueOf(doc));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("law_search", "{\"query\":\"违约金\"}", true, output);
        assertNamedUnverified(p, A585, "585");
    }

    @Test
    @DisplayName("B1 对照：节选到半句、以省略号收住的条文仍算正文；标题式的「关于……的规定……」不算")
    void anExcerptEndingInAnEllipsisIsStillTheProvision() {
        String excerpt = "《劳动合同法》第四十七条：经济补偿按劳动者在本单位工作的年限，每满一年支付一个月工资的标准向劳动者支付……";
        String args47 = "{\"title\":\"中华人民共和国劳动合同法\",\"number\":\"第四十七条\"}";
        var doc = LegalSourceCheck.fromDatabase("get_law_article", args47, excerpt);
        assertTrue(doc != null && doc.articles().contains("47"), String.valueOf(doc));
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", args47, "《劳动合同法》第四十七条 关于经济补偿标准的规定……"));
    }

    @Test
    @DisplayName("B1：官方法律网页只列了条号「《民法典》第585条」：不算查到")
    void anOfficialPageListingOnlyTheNumberIsNotASource() {
        assertTrue(LegalSourceCheck.fromOfficialPage("《民法典》第585条").articles().isEmpty());
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteOfficialPageRead("《民法典》第585条");
        assertNamedUnverified(p, A585, "585");
    }

    @Test
    @DisplayName("B1 对照：官方网页载有条文正文的照样算")
    void anOfficialPageWithTheProvisionTextCounts() {
        String page = "《中华人民共和国民法典》\n第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        assertTrue(LegalSourceCheck.fromOfficialPage(page).articles().contains("585"));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteOfficialPageRead(page);
        assertNull(p.finalAnswerReminder(A585));
        assertNull(p.finalNotice(A585));
    }

    // ---------- BLOCKING 3 ----------

    @Test
    @DisplayName("B3：供应商抬头一行、条文标题第二行、第三行「未找到」：算没查到")
    void notFoundAfterAVendorHeaderAndAHeading() {
        String output = "【北大法宝单条法规查询结果】\n《中华人民共和国民法典》第9999条\n未找到该条文。\n" + "检索说明。".repeat(100);
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999, output));
        assertNull(LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"9999\"}", output));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_9999, true, output);
        assertTrue(p.hasFailedArticles(), "9999 记为没查到");
        assertFalse(p.hasLawLookupSucceeded());
    }

    // ---------- BLOCKING 4 ----------

    @Test
    @DisplayName("B4：「…第584条与…第585条。（前者未核实）」只管 584，585 仍点名（收尾说明与出处提醒两边）")
    void formerInATrailingBracketOnlyCoversTheFirst() {
        String answer = "《民法典》第584条与《民法典》第585条。（前者未核实）";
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
    @DisplayName("B4 对照：句后括号「（未核实）」「（以上均未核实）」仍管整句")
    void aPlainTrailingBracketStillCoversTheSentence() {
        for (String answer : new String[]{
                "《民法典》第584条与《民法典》第585条。（未核实）",
                "《民法典》第584条与《民法典》第585条。（以上均未核实）"}) {
            LawSourceDownPolicy p = offeredNeverCalled();
            assertNull(p.finalAnswerReminder(answer), answer);
            assertNull(p.finalNotice(answer), answer);
            assertTrue(LegalSourceCheck.find(answer).isEmpty(), answer);
        }
    }

    // ---------- BLOCKING 6 ----------

    @Test
    @DisplayName("B6：原回答有无条号的条文原文引用，更正轮只标了 585：兜底仍点名所引条文与 584")
    void correctionDoesNotDropTheQuotedProvision() {
        String original = "根据《民法典》：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”\n"
                + "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。\n"
                + "按《民法典》第585条，可以请求酌减。\n"
                + "经核实。";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNotNull(p.finalAnswerReminder(original), "自称经核实却一次没查：补一轮");
        String notice = p.finalNotice("《民法典》第585条未核实。");
        assertNotNull(notice);
        assertTrue(notice.contains("所引条文"), notice);
        assertTrue(notice.contains("584"), notice);
    }

    @Test
    @DisplayName("B6 对照：更正写明「所引条文未核实」的，引文不再点名")
    void correctionThatMarksTheQuoteCoversIt() {
        String original = "根据《民法典》：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”\n"
                + "经核实。";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNotNull(p.finalAnswerReminder(original));
        assertNull(p.finalNotice("上面所引《民法典》条文原文未核实，请核对。"));
    }

    // ---------- SHOULD-FIX 4 ----------

    @Test
    @DisplayName("SF4：交给出处提醒的 585 在改写后的回答里已不再引用：收尾不补 585")
    void aRewrittenAnswerWithoutTheArticleGetsNoDeferredNote() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.finalAnswerReminder("按《民法典》第585条可以酌减。");
        assertNull(p.finalNotice("按《民法典》第585条可以酌减。", true), "交给出处提醒");
        assertNull(p.finalAnswerReminder("I need more facts."));
        p.finalNotice("I need more facts.", true);
        assertNull(p.deferredNotice(java.util.List.of()), "改写后的回答不再引用 585");
    }

    @Test
    @DisplayName("SF4 对照：同一回答没改写时，出处提醒没拿定的 585 照样补")
    void theSameAnswerStillGetsTheDeferredNote() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.finalAnswerReminder("按《民法典》第585条可以酌减。");
        assertNull(p.finalNotice("按《民法典》第585条可以酌减。", true));
        String deferred = p.deferredNotice(java.util.List.of());
        assertNotNull(deferred);
        assertTrue(deferred.contains("585"), deferred);
    }

    // ---------- SHOULD-FIX 1 ----------

    @Test
    @DisplayName("SF1：「根据本合同的规定，第120条」是合同条款")
    void contractRulesAreNotAStatute() {
        assertNull(sourceDown().finalAnswerReminder("根据本合同的规定，第120条约定付款期限为30日。"));
    }

    // ---------- SHOULD-FIX 2 ----------

    @Test
    @DisplayName("SF2：「全部12处涉及中国民事法律的问题」是在说法律：从严态下照标")
    void placesAboutLawFurtherAwayAreStillLegal() {
        assertTrue(LawSourceDownPolicy.hasUnverifiedLegalClaim("经查询，全部12处涉及中国民事法律的问题的结论均不变。", true));
        // Kimi 原句「处」与「法律」正好隔 6 字，旧窗口恰好够到；再远几个字旧窗口就够不到了
        assertTrue(LawSourceDownPolicy.hasUnverifiedLegalClaim("经查询，全部12处涉及中国民事与商事方面法律的问题的结论均不变。", true));
        assertFalse(LawSourceDownPolicy.hasUnverifiedLegalClaim("经查询，全部12处修改都已改好。", true), "对照：说改稿的不标");
    }

    // ---------- SHOULD-FIX 3 ----------

    @Test
    @DisplayName("SF3：真实短条文（宪法第二条，17 字）算查到原文")
    void aShortRealProvisionCounts() {
        // 输入改成法宝检索真实回执的逐条记录形状（search_article.raw）：检索结果里的自由文本条文不算出处（#3050 第八轮 B2）
        String output = "{\n  \"gid\": \"x\",\n  \"law_title\": \"中华人民共和国宪法\",\n  \"article_content\": \"第二条　中华人民共和国的一切权力属于人民。\","
                + "\n  \"article_number\": \"2.0\",\n  \"article_label\": \"第二条\"\n}";
        var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"一切权力\"}", output);
        assertNotNull(doc);
        assertTrue(doc.articles().contains("2"), doc.toString());
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("law_search", "{\"query\":\"一切权力\"}", true, output);
        String answer = "按《宪法》第2条，中华人民共和国的一切权力属于人民。";
        assertNull(p.finalAnswerReminder(answer));
        assertNull(p.finalNotice(answer));
    }
}

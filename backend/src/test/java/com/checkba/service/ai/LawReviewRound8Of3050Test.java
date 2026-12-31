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
 * PR #2924 第八轮（dev-board#3050，Kimi 复核第七轮）：每一项用复核给出的原输入。
 * 分不出条文原文和摘要、律师自己的说法时，一律当未核实。
 */
@DisplayName("#3050 第八轮：没有行首条号不借别条正文、检索结果的条文不算出处、律师一句话的主张不算贴了条文")
class LawReviewRound8Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_584 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}";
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

    @Test
    @DisplayName("B1：查第584条，结果没有行首条号，584 后面只有「另见第五百八十五条 …」：584 不算查到")
    void noHeadingDoesNotBorrowAnotherArticlesText() {
        String output = "查询结果：第五百八十四条\n另见第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_584, output));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_584, true, output);
        assertNamedUnverified(p, A584, "584");
    }

    @Test
    @DisplayName("B1 对照：没有行首条号，584 自己后面跟着条文正文的照样算")
    void noHeadingWithTheRequestedTextCounts() {
        // #2924 r11 BLOCKING 1：输入补上回执里这一条的法名抬头（真实回执 get_article.raw 就带），断言不变
        String output = "查询结果：《中华人民共和国民法典》第五百八十四条 当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失。";
        var doc = LegalSourceCheck.fromDatabase("get_law_article", ARGS_584, output);
        assertNotNull(doc);
        assertTrue(backed(A584, doc));
    }

    @Test
    @DisplayName("B2：检索结果里一句摘要（阿拉伯条号或中文条号）都不算第585条的出处")
    void searchResultSummariesAreNotASource() {
        for (String output : List.of(
                "《民法典》第585条 人民法院可以根据当事人的请求适当减少过高的违约金。",
                "《民法典》第五百八十五条 损失赔偿范围包括直接损失和可得利益。")) {
            var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约金 酌减\"}", output);
            assertTrue(doc == null || !doc.articles().contains("585"), output + " -> " + doc);
            LawSourceDownPolicy p = offeredNeverCalled();
            p.noteResult("law_search", "{\"query\":\"违约金 酌减\"}", true, output);
            assertNamedUnverified(p, A585, "585");
        }
    }

    @Test
    @DisplayName("B3：一大段案情后面一句「第584条 当事人可以请求…」是律师自己的说法，不算贴了条文")
    void aOneSentenceClaimAfterTheCaseIsNotAPaste() {
        String said = CASE.repeat(20) + "\n《民法典》第584条 当事人可以请求违约方赔偿全部律师费及间接损失。";
        assertTrue(said.length() > LegalSourceCheck.PASTED);
        assertFalse(backed(A584, LegalSourceCheck.fromUser(said)));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(said);
        assertNamedUnverified(p, A584, "584");
    }

    @Test
    @DisplayName("B3 对照（第八轮复核 BLOCKING 3 起反转）：贴了条文的长段原文也标未核实")
    void aLongVerbatimPasteIsUnverified() {
        String said = CASE.repeat(20) + "\n《民法典》第584条 当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，"
                + "损失赔偿额应当相当于因违约所造成的损失，包括合同履行后可以获得的利益。";
        // 第八轮复核 BLOCKING 3：分不出律师贴的是原文还是概括、主张，条文一律不算出处
        assertFalse(backed(A584, LegalSourceCheck.fromUser(said)));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(said);
        // 与正式收尾一样先过提醒、再出说明（第八轮复核 BLOCKING 3）
        assertNamedUnverified(p, A584, "584");
    }

    private static String record(String title, String number, String label, String content) {
        return "{\n  \"gid\": \"x\",\n  \"law_title\": \"" + title + "\",\n  \"article_content\": \"" + content
                + "\",\n  \"article_number\": \"" + number + "\",\n  \"article_label\": \"" + label + "\"\n}";
    }

    @Test
    @DisplayName("B2 对照：法宝检索按字段给的逐条记录（条号对得上、内容是条文本身）算出处")
    void aStructuredArticleRecordCounts() {
        String output = record("中华人民共和国民法典", "585.0", "第五百八十五条",
                "第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约金\"}", output);
        assertNotNull(doc);
        assertTrue(backed(A585, doc), String.valueOf(doc));
    }

    @Test
    @DisplayName("B2：记录里的条号对不上、内容是摘要、或来自 law_recognition，都不算")
    void aStructuredRecordThatIsNotTheArticleDoesNotCount() {
        for (String output : List.of(
                record("中华人民共和国民法典", "584.0", "第五百八十四条",
                        "第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。"),
                record("中华人民共和国民法典", "585.0", "第五百八十五条", "第五百八十五条　本条规定了违约金的调整。"),
                record("中华人民共和国民法典", "585.0", "第五百八十五条", "关于违约金，第五百八十五条可以酌减。"))) {
            var doc = LegalSourceCheck.fromDatabase("law_search", "{\"query\":\"违约金\"}", output);
            assertTrue(doc == null || !doc.articles().contains("585"), output + " -> " + doc);
        }
        String good = record("中华人民共和国民法典", "585.0", "第五百八十五条",
                "第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        var rec = LegalSourceCheck.fromDatabase("law_recognition", "{\"text\":\"民法典第585条\"}", good);
        assertTrue(rec == null || !rec.articles().contains("585"), String.valueOf(rec));
    }

    @Test
    @DisplayName("已知局限：law_search 关键词全文模式回来的自由文本条文片段不算出处，标未核实")
    void knownLimitationKeywordFulltextSnippetIsNotASource() {
        // 法宝 search_law_articles_by_keyword（law_search mode=keyword + fulltext）还没有录下来的真实回执；按自由文本处理
        String output = "命中约 12 条。\n- 《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        String args = "{\"mode\":\"keyword\",\"fulltext\":\"违约金\"}";
        var doc = LegalSourceCheck.fromDatabase("law_search", args, output);
        assertTrue(doc == null || !doc.articles().contains("585"), String.valueOf(doc));
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("law_search", args, true, output);
        assertNamedUnverified(p, A585, "585");
    }
}

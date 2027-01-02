// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PR #2924 第十一、十二轮复核（dev-board#3050）的 BLOCKING：单条查询（get_law_article）的回执怎样才算所查那部法、那一条的出处。
 * 输入照复核报告原样写。条件 1：别的法的条文永远不算所查那部法的出处；分不清时不算。
 */
@DisplayName("#3050 第十一、十二轮复核：单条查询的法名与条号核对（英文法名、司法解释简称、多条记录、之一、引号与序号）")
class LawReviewRound12Of3050Test {

    private static final String CIVIL_47 = "《中华人民共和国民法典》第四十七条 自然人有下列情形之一的，利害关系人可以向人民法院申请宣告该自然人死亡。";
    private static final String COMPANY_47 = "《中华人民共和国公司法》第四十七条 全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。";
    private static final String A47 = "按《民法典》第47条处理。";

    private static boolean backed(String answer, LegalSourceCheck.Doc doc) {
        if (doc == null) return false;
        var item = LegalSourceCheck.find(answer).get(0);
        return LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(doc)), Map.of());
    }

    private static LegalSourceCheck.Doc get(String args, String output) {
        return LegalSourceCheck.fromDatabase("get_law_article", args, output);
    }

    @Test
    @DisplayName("B1：所查法名是英文「Civil Code」、回执是《公司法》第四十七条：不算《民法典》第47条的出处")
    void englishTitleReturningAnotherLawIsNotASource() {
        var doc = get("{\"title\":\"Civil Code\",\"number\":\"47\"}", COMPANY_47);
        assertFalse(backed(A47, doc), String.valueOf(doc));
        // 英文名换不成中文的：比不了，不算
        assertFalse(backed(A47, get("{\"title\":\"Some Unknown Act\",\"number\":\"47\"}", CIVIL_47)));
        // 对照：英文名能换成中文、回执就是民法典这一条，照样算
        assertTrue(backed(A47, get("{\"title\":\"Civil Code\",\"number\":\"47\"}", CIVIL_47)));
    }

    @Test
    @DisplayName("B2：所查是司法解释全称、回执写的是常用简称《合同编通则解释》：同一部，算出处")
    void interpretationUnderItsShortNameIsTheSameLaw() {
        var doc = get("{\"title\":\"最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释\",\"number\":\"65\"}",
                "《合同编通则解释》第六十五条 约定的违约金超过造成损失的百分之三十的，一般可以认定为过分高于造成的损失。");
        assertTrue(backed("按《合同编通则解释》第65条处理。", doc), String.valueOf(doc));
        // 简称归一不能把民法典本身也算进去
        assertFalse(backed("按《民法典》第65条处理。", doc), String.valueOf(doc));
    }

    @Test
    @DisplayName("B3：回执先是《民法典》第四十七条、后接《公司法》第四十七条：民法典这一条算，公司法那条不算，也不取它的文字")
    void matchingRecordCountsEvenWhenAnotherLawFollows() {
        var doc = get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}", CIVIL_47 + "\n" + COMPANY_47);
        assertTrue(backed(A47, doc), String.valueOf(doc));
        assertFalse(backed("按《公司法》第47条处理。", doc), String.valueOf(doc));
        // 另一条里的利率不算这一条的
        var rated = get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}", CIVIL_47 + "\n" + COMPANY_47.replace("。", "，年利率不超过24%。"));
        assertTrue(backed(A47, rated), String.valueOf(rated));
        assertFalse(backed("年利率24%", rated), String.valueOf(rated));
        // 只有别的法的记录、正文里顺带提到所查的法：不算
        assertFalse(backed(A47, get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}",
                COMPANY_47.replace("。", "，参照《中华人民共和国民法典》第四十七条的规定。"))));
    }

    @Test
    @DisplayName("B4：所查「133.1」或「第133条之一」、回执是第一百三十三条之一：算；之一与第133条互不顶替")
    void articleZhiYiMatchesOnlyItself() {
        String zhi = "《中华人民共和国民法典》第一百三十三条之一 民事法律行为可以基于双方或者多方的意思表示一致成立。";
        String plain = "《中华人民共和国民法典》第一百三十三条 民事法律行为是民事主体通过意思表示设立、变更、终止民事法律关系的行为。";
        var doc = get("{\"title\":\"民法典\",\"number\":\"133.1\"}", zhi);
        assertTrue(backed("按《民法典》第133条之一处理。", doc), String.valueOf(doc));
        assertFalse(backed("按《民法典》第133条处理。", doc), String.valueOf(doc));
        assertTrue(backed("按《民法典》第133条之一处理。", get("{\"title\":\"民法典\",\"number\":\"第133条之一\"}", zhi)));
        // 查第133条回来之一、查之一回来第133条：都不算
        assertFalse(backed("按《民法典》第133条处理。", get("{\"title\":\"民法典\",\"number\":\"133\"}", zhi)));
        assertFalse(backed("按《民法典》第133条之一处理。", get("{\"title\":\"民法典\",\"number\":\"133.1\"}", plain)));
        assertTrue(backed("按《民法典》第133条处理。", get("{\"title\":\"民法典\",\"number\":\"133\"}", plain)));
    }

    @Test
    @DisplayName("r12 B1：句中 ASCII 引号里提到所查那条，不是记录抬头")
    void quotedMentionIsNotAHeading() {
        String reply = COMPANY_47 + "\n关联引文：\"《中华人民共和国民法典》第四十七条\"。后文继续说明公司股东应当按期足额缴纳出资。";
        assertFalse(backed(A47, get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}", reply)));
    }

    @Test
    @DisplayName("r12 B1（JSON）：text 字段里转义换行后一行以所查的法开头，结构化字段却写着别的法：不算")
    void jsonRecordOfAnotherLawIsNotASource() {
        // JSON 回执：text 字段里一行以所查的法开头，但这条记录的结构化字段是《公司法》第47条
        String json = "{\"result\": {\"content\": [{\"text\": \"《中华人民共和国公司法》第四十七条 全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。"
                + "\\n《中华人民共和国民法典》第四十七条 后文继续说明公司股东应当按期足额缴纳出资。\", \"type\": \"text\"}], "
                + "\"structuredContent\": {\"law_title\": \"中华人民共和国公司法\", \"article_number\": \"47\", "
                + "\"article_content\": \"第四十七条 全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。\"}}}";
        assertFalse(backed(A47, get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}", json)));
        // 对照：JSON 字段值开头就是所查那条，照样算
        String good = "{\"result\": {\"content\": [{\"text\": \"" + CIVIL_47 + "\", \"type\": \"text\"}], "
                + "\"structuredContent\": {\"law_title\": \"中华人民共和国民法典\", \"article_number\": \"47\"}}}";
        assertTrue(backed(A47, get("{\"title\":\"中华人民共和国民法典\",\"number\":\"47\"}", good)));
    }

    @Test
    @DisplayName("r12 B2：记录前带中文序号「（一）」「一、」：照样是抬头，算出处")
    void chineseOrdinalBeforeHeading() {
        assertTrue(backed(A47, get("{\"title\":\"民法典\",\"number\":\"47\"}", "（一）" + CIVIL_47)));
        assertTrue(backed(A47, get("{\"title\":\"民法典\",\"number\":\"47\"}", "一、" + CIVIL_47)));
        assertFalse(backed(A47, get("{\"title\":\"民法典\",\"number\":\"47\"}", "（一）" + COMPANY_47)));
    }

    @Test
    @DisplayName("r12 B3：回答里未收录的英文法名「Companies Act」不能当成所查的《民法典》")
    void unknownEnglishLawInAnswerIsNotTheChineseLaw() {
        var doc = get("{\"title\":\"Civil Code\",\"number\":\"47\"}", CIVIL_47);
        assertFalse(backed("Article 47 of the Companies Act", doc), String.valueOf(doc));
        // 对照：收录了的英文名照样算
        assertTrue(backed("Article 47 of the Civil Code", doc), String.valueOf(doc));
    }

    @Test
    @DisplayName("r12 SHOULD 1：记录后面跟十万个空行，找记录抬头不会二次回退")
    void manyBlankLinesStayFast() {
        String reply = "《中华人民共和国民法典》第一百三十三条 民事法律行为是民事主体通过意思表示设立、变更、终止民事法律关系的行为。" + "\n".repeat(100_000);
        long t0 = System.nanoTime();
        String record = LegalSourceCheck.matchingRecord("民法典", "133", reply);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(reply, record);
        assertTrue(ms < 2_000, "took " + ms + " ms");
    }

    @Test
    @DisplayName("英文回执：所查《民法典》第585条回来「Article 585 …」算出处；前面先是别的法的记录、或写明是别的法的，不算")
    void englishRecordOfTheRequestedLaw() {
        String args = "{\"title\":\"Civil Code\",\"number\":\"585\"}";
        String civil = "Article 585 The parties may agree that when one party breaches the contract, it shall pay a certain amount of liquidated damages.";
        String company = "Article 585 of the Company Law A company shall keep its accounting books in accordance with the law.";
        String a585 = "Article 585 of the Civil Code applies.";
        assertTrue(backed(a585, get(args, civil)));
        assertTrue(backed(a585, get(args, civil + "\n" + company)));
        assertFalse(backed(a585, get(args, company)));
        assertFalse(backed(a585, get(args, company + "\n" + civil)));
    }

    private static final int BLANK_LINES = 100_000, SPACES = 100_000;

    private static void fastFromDatabase(String padding) {
        String reply = "《中华人民共和国民法典》第一百三十三条 民事法律行为是民事主体通过意思表示设立、变更、终止民事法律关系的行为。" + padding;
        get("{\"title\":\"民法典\",\"number\":\"133\"}", "《中华人民共和国民法典》第一百三十三条 预热"); // 类加载与正则编译不计时
        long t0 = System.nanoTime();
        var doc = get("{\"title\":\"民法典\",\"number\":\"133\"}", reply);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(backed("按《民法典》第133条处理。", doc), String.valueOf(doc));
        assertTrue(ms < 1_000, "took " + ms + " ms");
    }

    @Test
    @DisplayName("单条查询回执后面跟十万个空行：读回执不会回退得很慢")
    void fromDatabaseWithManyBlankLines() {
        fastFromDatabase("\n".repeat(BLANK_LINES));
    }

    @Test
    @DisplayName("单条查询回执后面一行十万个空格：读回执不会回退得很慢")
    void fromDatabaseWithOneLongLineOfSpaces() {
        fastFromDatabase("\n" + " ".repeat(SPACES));
    }
}

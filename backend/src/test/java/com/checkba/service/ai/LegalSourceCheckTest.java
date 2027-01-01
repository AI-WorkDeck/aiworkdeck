// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.assignment.AssignmentTexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2969：法条、利率、LPR 倍数有没有出处。 */
class LegalSourceCheckTest {
    private static final LegalSourceCheck.Basis NOTHING = new LegalSourceCheck.Basis(List.of());

    private static List<String> named(String text) {
        return LegalSourceCheck.named(LegalSourceCheck.find(text));
    }

    private static void noted(String text, String... names) {
        assertEquals(List.of(names), named(text), text);
    }

    /** 材料里写着 source 时，text 里的每一处都有出处。 */
    private static boolean backed(String text, LegalSourceCheck.Doc source) {
        var items = LegalSourceCheck.find(text);
        assertFalse(items.isEmpty(), "nothing to check in: " + text);
        var basis = new LegalSourceCheck.Basis(List.of(source));
        return items.stream().allMatch(i -> LegalSourceCheck.known(i, basis, Map.of()));
    }

    private static boolean backed(String text, String source) {
        return backed(text, LegalSourceCheck.collect(source, false));
    }

    @Test
    @DisplayName("带法名的法条、司法解释、一百条以上的裸条号都要核对")
    void articlesOfLaw() {
        noted("按《民法典》第585条，违约金可以调整。", "《民法典》第585条");
        noted("**《民法典》第585条**可以适用。", "《民法典》第585条");
        noted("依照合同法第一百一十三条处理。", "合同法第一百一十三条");
        noted("根据解释第65条，一般会调整。", "解释第65条");
        noted("依据《合同编通则解释》第六十五条。", "《合同编通则解释》第六十五条");
        noted("《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则的解释》第65条规定了标准。", "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则的解释》第65条");
        noted("参照司法解释第三条。", "司法解释第三条");
        noted("民法典合同编第五百八十五条规定了违约金。", "民法典合同编第五百八十五条");
        noted("法院可能依第585条酌减。", "第585条");
        noted("《民法典》第584条、第585条均可适用。", "《民法典》第584条", "《民法典》第585条");
        noted("《民法典》第585条适用。第585条还规定了酌减。", "《民法典》第585条");
        noted("Article 585 of the Civil Code applies.", "Article 585 of the Civil Code");
        noted("Under Civil Code, Article 585, the court may reduce it.", "Civil Code, Article 585");
        noted("See Section 12 of the Trade Union Act.", "Section 12 of the Trade Union Act");
    }

    @Test
    @DisplayName("利率与 LPR 倍数")
    void ratesAndMultiples() {
        noted("法院一般会调整为（目前约年化14%左右）。", "年化14%");
        noted("上限是年利率24%。", "年利率24%");
        noted("逾期利息按日千分之三计算。", "千分之三");
        noted("月息2‰。", "月息2‰");
        noted("年利率（24%）偏高。", "24%");
        noted("年利率百分之二十四。", "年利率百分之二十四");
        noted("Interest accrues at 24% per annum.", "24%");
        noted("The APR is 36 per cent.", "36 per cent");
        noted("一般不超过LPR四倍。", "LPR四倍");
        noted("调整为LPR的4倍。", "LPR的4倍");
        noted("按LPR或LPR的1.3-1.5倍计算。", "LPR的1.3-1.5倍");
        noted("按四倍LPR计算。", "四倍LPR");
        noted("按LPR 加计50%计算。", "LPR 加计50%");
        noted("It is capped at four times LPR.", "four times LPR");
        noted("It is capped at 4 times the one-year LPR.", "4 times the one-year LPR");
    }

    @Test
    @DisplayName("真实回答里的句子：该提醒的")
    void sentencesFromRealAnswersThatAreNoted() {
        noted("法院可能依据《民法典》第585条予以酌减。", "《民法典》第585条");
        noted("8月14日当日不计入（《民法典》第 201 条第 1 款）。", "《民法典》第 201 条第 1 款");
        noted("按《民法典》第五百八十五条及司法解释，超过造成损失的 30% 即可认定为过高。", "《民法典》第五百八十五条");
        noted("违约金上限（LPR四倍或年利率24%）。", "LPR四倍", "年利率24%");
        noted("根据《民法典》第585条及《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则的解释》第65条，一般会调整为LPR的4倍（目前约年化14%左右）。",
                "《民法典》第585条", "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则的解释》第65条", "LPR的4倍", "年化14%");
    }

    @Test
    @DisplayName("合同条款、诉状段落、款项与损失的比例、由同一段话里的日率折出来的年化：不提醒")
    void whatIsNeverNoted() {
        for (String s : List.of("第三条约定了付款时间。", "合同第3.2条约定交货。", "第4.1条写明了违约责任。", "Payment is due under Article 1.", "Article 12 of the Agreement applies.",
                "Section 3 of the Lease Agreement applies.", "答辩状第三条承认收货。", "《买卖合同》第一百二十条约定了管辖。", "本合同第一百二十条约定了管辖。", "定义与解释第1条已写明。", "请解释第三条的含义。",
                "支付40%预付款。", "超过造成损失的30%。", "年化收益率8%。", "增值税税率13%。", "It acquires a 51% interest in the company.", "He holds a 30% interest.",
                "每日千分之三（年化约109.5%）。", "日千分之三（年化约108%）。", "合同约定每日万分之五的违约金，折合年化约18.25%。", "按欠付金额的万分之五（0.05%）支付违约金。",
                "违约金按LPR一定倍数计算。", "一般参照LPR或实际损失。", "")) assertEquals(List.of(), named(s), s);
        assertEquals(List.of(), LegalSourceCheck.find(null));
    }

    @Test
    @DisplayName("模型自己标了未核实的不再说一遍；一句「以上法条均未核实」管整篇")
    void whatTheModelMarkedItself() {
        for (String s : List.of("按《民法典》第585条（未核实），可以酌减。", "按《民法典》第585条。（待核实）", "年利率24%（未经核对）。", "Article 585 of the Civil Code (unverified) applies.",
                "Four times LPR is the usual cap, to be verified.", "按《民法典》第585条酌减，年利率24%。\n以上法条均未核实。")) assertEquals(List.of(), named(s), s);
        noted("按《民法典》第585条（未核实），年利率另计。\n上限是年利率24%。", "年利率24%");
    }

    @Test
    @DisplayName("法条的出处：法名要对得上；小条号要真有一处引用，或者出自法律数据库")
    void sourcesOfArticles() {
        assertTrue(backed("《民法典》第585条", "依照《中华人民共和国民法典》第五百八十五条第二款"));
        assertTrue(backed("Article 585 of the Civil Code", "《民法典》第五百八十五条"));
        assertTrue(backed("《民法典》第585条", "适用《民法典》的规定，见第五百八十五条"));
        assertTrue(backed("第585条", "第五百八十五条 当事人可以约定"));
        assertFalse(backed("《民法典》第585条", "《民法典》第584条"));
        assertFalse(backed("《民法典》第585条", "《公司法》第一百条"));
        assertTrue(backed("解释第65条", "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释》第六十五条"));
        assertTrue(backed("《合同编通则解释》第65条", "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释》第六十五条"));
        String loose = "附：《合同编通则解释》一份。本合同第六十五条约定了管辖。";
        assertFalse(backed("《合同编通则解释》第65条", loose), "a contract's own clause 65 is not the interpretation's");
        assertTrue(backed("《合同编通则解释》第65条", LegalSourceCheck.collect(loose, true)), "a legal database result is");
        assertTrue(backed("《民事诉讼法》第65条", "中华人民共和国民事诉讼法\n第六十五条 当事人对自己提出的主张应当及时提供证据。"), "the statute's own text");
    }

    @Test
    @DisplayName("利率的出处：写法不同算同一个，日、月、年之间折算的也算")
    void sourcesOfRates() {
        for (String source : List.of("0.3%", "3‰", "千分之三", "百分之零点三", "０.３％", "| 日利率 | 0.003 |")) assertTrue(backed("逾期利息按日千分之三计算", source), source);
        assertTrue(backed("折合年化约14.6%", "日利率万分之四"));
        assertTrue(backed("月利率2%", "年利率24%"));
        assertTrue(backed("年利率24%", "月利率2%"));
        assertTrue(backed("LPR四倍", "一年期贷款市场报价利率4倍"));
        assertTrue(backed("LPR的1.5倍", "按LPR加计50%"));
        assertFalse(backed("年化14%", "年利率24%"));
        assertFalse(backed("LPR四倍", "按LPR计算，4倍工资"));
    }

    @Test
    @DisplayName("律师的话：利率算；法条不论短句还是贴进来的一大段都不算")
    void theUsersOwnWords() {
        assertTrue(backed("年利率24%", LegalSourceCheck.fromUser("按年利率24%算")));
        assertFalse(backed("《民法典》第585条", LegalSourceCheck.fromUser("按《民法典》第585条写")));
        // #3050 第六轮 B2：长长一段话里只点到条号、没贴条文，不算出处（贴了条文正文也不算，见下一条）
        assertFalse(backed("《民法典》第585条", LegalSourceCheck.fromUser("《民法典》第585条" + "，双方对违约金有争议".repeat(60))));
        // 第八轮复核 BLOCKING 3 起反转：贴了第五百八十五条第二款全文也不算出处——分不出是原文还是律师自己的概括、主张，标未核实
        assertFalse(backed("《民法典》第585条", LegalSourceCheck.fromUser("《民法典》第585条 约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加；约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。" + "双方对违约金有争议，".repeat(60))));
    }

    @Test
    @DisplayName("法律数据库：查到了，参数里的法名条号也算；没查到、不可用都不算")
    void legalDatabases() {
        String args = "{\"title\":\"民法典\",\"number\":\"第五百八十五条\"}";
        // #2924 r11 BLOCKING 1：单条查询的法名取自回执里这一条的抬头（真实回执 get_article.raw 就带），输入补上抬头，断言不变
        assertTrue(backed("《民法典》第585条", LegalSourceCheck.fromDatabase("get_law_article", args, "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当支付一定数额的违约金。")));
        String longEnSkip = "Statute lookup is unavailable this time: " + "detail ".repeat(80);
        for (String none : List.of(
                "未找到《民法典》第585条",
                "Error: 《民法典》第585条",
                "法规检索本次不可用：《民法典》第585条",
                "Statute lookup is unavailable this time: This task has reached the spending cap you set.",
                longEnSkip,
                "900001 积分不足，请前往 mcp.pkulaw.com/console 充值",
                "{\"code\":900001,\"message\":\"积分不足，请前往 mcp.pkulaw.com/console 充值\"}",
                "积分不足，请前往 mcp.pkulaw.com/console 充值",
                "[]", "")) {
            assertNull(LegalSourceCheck.fromDatabase("get_law_article", args, none), none);
        }
        // 正文里偶然提到「会员积分不足」或金额「900001元」的真实法条/案例不能误判成法宝积分用完
        // #2924 r12：单条查询的法名抬头要在一条记录的开头（正文中间顺带提到的不算），输入补上这一条的抬头，断言不变
        assertTrue(backed("《民法典》第585条", LegalSourceCheck.fromDatabase("get_law_article", args,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当支付一定数额的违约金。\n"
                        + "案情：原告主张其会员积分不足无法兑换，请求赔偿900001元，本院援引《民法典》第五百八十五条予以酌减。")));
        for (String t : List.of("law_search", "get_law_article", "law_recognition", "case_search", "courtlistener_search", "mcp__legal__find")) assertTrue(LegalSourceCheck.isLegalDatabase(t), t);
        for (String t : List.of("search_web", "browse_url", "qichacha_query", "extract_file_text")) assertFalse(LegalSourceCheck.isLegalDatabase(t), t);
    }

    @Test
    @DisplayName("官方法律网页按解析出来的主机名认")
    void officialPages() {
        for (String u : List.of("https://flk.npc.gov.cn/detail2.html?x", "https://www.court.gov.cn/a", "https://www.legislation.gov.uk/x", "https://eur-lex.europa.eu/x")) assertTrue(LegalSourceCheck.officialPage(u), u);
        for (String u : List.of("https://gov.cn.evil.com/", "https://evil.com/?u=flk.npc.gov.cn", "https://flk.npc.gov.cn@evil.com/", "https://mygov.cn/", "ftp://www.court.gov.cn/", "not a url", "")) assertFalse(LegalSourceCheck.officialPage(u), u);
    }

    @Test
    @DisplayName("助理本对话里整份写的文件不算；改过的文件，只有它自己写进去的那几处不算")
    void theAssistantsOwnWriting() {
        var item = LegalSourceCheck.find("《民法典》第585条").get(0);
        var doc = LegalSourceCheck.collect("《民法典》第585条", false);
        assertTrue(LegalSourceCheck.known(item, NOTHING, Map.of(9L, doc)));
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(), Map.of(), Set.of(9L)), Map.of(9L, doc)));
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(doc.without(List.of(doc))), Map.of(9L, Set.of(doc)), Set.of()), Map.of(9L, doc)));
        assertTrue(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(), Map.of(9L, Set.of()), Set.of()), Map.of(9L, doc)), "it was in the file before the edit");
        assertTrue(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(), Map.of(10L, Set.of(doc)), Set.of(10L)), Map.of(9L, doc)), "written into another file");
        assertTrue(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(doc), Map.of(9L, Set.of(doc)), Set.of()), Map.of()), "read before the edit");
        var args = LegalSourceCheck.writeArgs("{\"fileName\":\"第585条.docx\",\"findText\":\"旧\",\"replaceText\":\"《民法典》第585条\",\"cells\":[{\"value\":\"年利率24%\"}]}");
        assertEquals("旧\n", args.old());
        assertEquals("《民法典》第585条\n年利率24%\n", args.fresh());
    }

    @Test
    @DisplayName("助理写进一份文件的字，不影响另一份文件里本来就有的引用；同一份文件第二次改，原文照样算")
    void writingInAnotherFileDoesNotInvalidateAnExistingCitation() {
        String conv = "review-2969-" + java.util.UUID.randomUUID(), citation = "《民法典》第585条";
        FileReadLedger.noteWritten(conv, 10L);
        FileReadLedger.noteOwnWriting(conv, 10L, citation, null);
        FileReadLedger.noteOwnWriting(conv, 9L, "乙方", "乙 方");
        var original = LegalSourceCheck.collect(citation, false);
        var item = LegalSourceCheck.find(citation).get(0);
        assertTrue(LegalSourceCheck.known(item, FileReadLedger.legal(conv), Map.of(9L, original)));
        assertFalse(LegalSourceCheck.known(item, FileReadLedger.legal(conv), Map.of(10L, original)));
        FileReadLedger.noteLegal(conv, FileReadLedger.NO_ID, original);
        assertTrue(LegalSourceCheck.known(item, FileReadLedger.legal(conv), Map.of()), "the document in the Office window is another file");
        String window = conv + "-window";
        FileReadLedger.noteOwnWriting(window, FileReadLedger.NO_ID, citation, null);
        FileReadLedger.noteLegal(window, FileReadLedger.NO_ID, original);
        assertFalse(LegalSourceCheck.known(item, FileReadLedger.legal(window), Map.of()), "its own words in the Office window");
        FileReadLedger.noteLegal(window, null, original);
        assertTrue(LegalSourceCheck.known(item, FileReadLedger.legal(window), Map.of()), "a file it did not write");

        String twice = conv + "-twice";
        FileReadLedger.noteOwnWriting(twice, 9L, "年利率24%", "原文");
        FileReadLedger.noteOwnWriting(twice, 9L, "逾期付款", "依照《民法典》第585条，年利率24%");
        assertTrue(LegalSourceCheck.known(item, FileReadLedger.legal(twice), Map.of()), "the old text of the second edit was in the file");
        assertFalse(LegalSourceCheck.known(LegalSourceCheck.find("年利率24%").get(0), FileReadLedger.legal(twice), Map.of()), "its own words from the first edit");
    }

    @Test
    @DisplayName("一个对话记满了：整本不要，不再提醒，而不是丢掉几份出处")
    void aFullLedgerSaysNothing() {
        String conv = "review-2969-" + java.util.UUID.randomUUID();
        int cost = FileReadLedger.DOC_COST + LegalSourceCheck.collect("《民法典》第1条", false).size(), fit = FileReadLedger.MAX_LEGAL / cost;
        for (int i = 1; i <= fit; i++) FileReadLedger.noteLegal(conv, null, LegalSourceCheck.collect("《民法典》第" + i + "条", false));
        FileReadLedger.noteLegal(conv, null, LegalSourceCheck.collect("《民法典》第1条", false));
        assertNotNull(FileReadLedger.legal(conv), "read twice, counted once");
        FileReadLedger.noteLegal(conv, null, LegalSourceCheck.collect("《民法典》第" + (fit + 1) + "条", false));
        assertNull(FileReadLedger.legal(conv));
        FileReadLedger.noteLegal(conv, null, LegalSourceCheck.collect("《民法典》第1条", false));
        assertNull(FileReadLedger.legal(conv), "it stays silent");
    }

    @Test
    @DisplayName("没有法条的写入不占地方；写过的文件、一份材料里的条数都算进同一个上限，满了不再记")
    void emptyWritingFileIdsAndOneLargeFileShareTheLimit() {
        String conv = "review-2969-" + java.util.UUID.randomUUID();
        for (long id = 1; id <= 2_001; id++) FileReadLedger.noteOwnWriting(conv, id, "甲方", "");
        assertEquals(Set.of(), FileReadLedger.ownFiles(conv));
        for (long id = 1; id <= FileReadLedger.MAX_LEGAL; id++) FileReadLedger.noteWritten(conv, id);
        FileReadLedger.noteWritten(conv, 1L);
        assertNotNull(FileReadLedger.legal(conv), "the same file is counted once");
        FileReadLedger.noteWritten(conv, FileReadLedger.MAX_LEGAL + 1L);
        FileReadLedger.noteWritten(conv, 7L);
        assertNull(FileReadLedger.legal(conv));
        assertEquals(Set.of(), FileReadLedger.ownFiles(conv), "nothing is kept once it is full");

        StringBuilder large = new StringBuilder();
        for (int i = 1; i <= FileReadLedger.MAX_LEGAL; i++) large.append("利率0.").append(String.format("%06d", i)).append('\n');
        FileReadLedger.noteLegal(conv + "-large", null, LegalSourceCheck.collect(large.toString(), false));
        assertNull(FileReadLedger.legal(conv + "-large"));
    }

    @Test
    @DisplayName("司法解释里的法律简称、繁体法名，是同一部；两部不同的法律不是")
    void aliasesAndTraditionalNamesAreStillTheSameSource() {
        String full = "《最高人民法院关于适用〈中华人民共和国民事诉讼法〉的解释》第九十条";
        assertTrue(backed("《民诉法解释》第90条", full));
        assertTrue(backed("《民诉解释》第90条", full));
        assertTrue(backed("《劳动合同法》第39条", "《勞動合同法》第三十九條"));
        assertTrue(backed("《個人信息保護法》第13條", "《个人信息保护法》第十三条"));
        assertTrue(backed("《個人資訊保護法》第13條", "《个人信息保护法》第十三条"));
        assertTrue(backed("《网络安全法》第21条", "依網路安全法第二十一條"));
        assertTrue(backed("《反垄断法》第22条", "《反壟斷法》第二十二條"));
        assertFalse(backed("《刑诉法解释》第90条", full));
        assertFalse(backed("《劳动合同法》第39条", "《劳动法》第三十九条"));
        assertFalse(backed("《劳动合同法》第19条", "《劳动合同法实施条例》第十九条"));
    }

    @Test
    @DisplayName("材料里写的是一段连续条文：中间的条文也算，再宽也算；别的法律的不算")
    void aSourceRangeIncludesItsMiddleArticle() {
        for (String range : List.of("《民法典》第584条至第586条", "《民法典》第584-586条", "《民法典》第五百八十四条到第五百八十六条", "Articles 584 to 586 of the Civil Code", "Civil Code, Articles 584-586")) {
            assertTrue(backed("《民法典》第585条", range), range);
            assertFalse(backed("《民法典》第587条", range), range);
        }
        assertFalse(backed("《民法典》第65条", "《公司法》第64条至第66条"));
        for (String wide : List.of("《民法典》第584条至第785条", "《民法典》第1条至第1260条", "Articles 584 to 785 of the Civil Code",
                "《民法典》第1条至第9999条", "《民法典》第1条至第10000条", "《民法典》第1条至第100000条", "《民法典》第1-100000条", "《民法典》第一条至第十万条",
                "《民法典》第1条至第999999999999条", "Articles 1 to 100000 of the Civil Code")) assertTrue(backed("《民法典》第585条", wide), wide);
        assertFalse(backed("《民法典》第585条", "《民法典》第586条至第1260条"));
        assertFalse(backed("《民法典》第585条", "《民法典》第586条至第100000条"));
        assertFalse(backed("《民法典》第65条", "《公司法》第1条至第266条"));
        assertFalse(backed("《民法典》第65条", "《公司法》第1条至第100000条"));
        assertFalse(backed("《民法典》第65条", "《租赁合同》第1条至第300条。依照《民法典》处理。"));
        var item = LegalSourceCheck.find("《民法典》第585条").get(0);
        var file = LegalSourceCheck.collect("《民法典》第584条至第785条", false);
        assertFalse(LegalSourceCheck.known(item, new LegalSourceCheck.Basis(List.of(), Map.of(9L, Set.of(file)), Set.of()), Map.of(9L, file)), "its own range");
    }

    @Test
    @DisplayName("「第133条之一」与「第133条」是两条")
    void anInsertedArticleIsNotItsBaseArticle() {
        assertFalse(backed("《刑法》第133条之一", "《刑法》第133条"));
        assertFalse(backed("《刑法》第133条", "《刑法》第133条之一"));
        assertTrue(backed("《刑法》第133条之一", "《刑法》第一百三十三条之一"));
        noted("《刑法》第133条与《刑法》第133条之一都要看。", "《刑法》第133条", "《刑法》第133条之一");
    }

    @Test
    @DisplayName("法律数据库的空回执，多长都是没查到；很长的正文里写着「未找到」照样是正文")
    void aLongEmptyDatabaseEnvelopeIsStillEmpty() {
        String args = "{\"title\":\"民法典\",\"number\":\"585\"}", padding = "诊断说明".repeat(120);
        for (String empty : List.of("{\"data\":[],\"message\":\"未找到该条文\",\"detail\":\"" + padding + "\"}", "{\"results\":[],\"query\":\"《民法典》第585条" + padding + "\"}",
                "{\"error\":\"timeout\",\"data\":\"《民法典》第585条" + padding + "\"}", "{\"status\":\"error\",\"detail\":\"《民法典》第585条" + padding + "\"}")) {
            assertTrue(empty.length() > 400);
            assertNull(LegalSourceCheck.fromDatabase("get_law_article", args, empty), empty);
        }
        // #2924 r11 BLOCKING 1：单条查询的法名取自回执里这一条的抬头（真实回执 get_article.raw 就带），输入补上抬头，断言不变
        String real = "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当支付一定数额的违约金。" + "受让人未找到债务人的，按照约定处理。".repeat(40);
        assertTrue(backed("《民法典》第585条", LegalSourceCheck.fromDatabase("get_law_article", args, real)));
        assertTrue(backed("《民法典》第585条", LegalSourceCheck.fromDatabase("get_law_article", args, "{\"data\":[{\"text\":\"" + real + "\"}],\"message\":\"\"}")));
    }

    @Test
    @DisplayName("回答里照抄了我们自己的提醒：那几处不再核对；另写的新法条照样核对")
    void ourOwnNoticeIsNotContent() {
        for (String[] t : new String[][]{{"按《民法典》第585条可以酌减。", "《民法典》第585条"}, {"按《民法典》第585條可以酌減，請確認。", "《民法典》第585條"},
                {"Article 585 of the Civil Code applies.", "Article 585 of the Civil Code"}}) {
            noted(t[0], t[1]);
            String note = AssignmentTexts.legalSourceNotice(t[0], List.of(t[1]), List.of());
            assertEquals(List.of(), named(t[0] + "\n\n" + note), t[0]);
            assertEquals(List.of(), named(note), note);
            noted(t[0] + " 《公司法》第21条另有规定。\n\n" + note, "《公司法》第21条");
        }
    }

    @Test
    @DisplayName("很长的材料：分段看，跨段的法名与条号照样对上；要停就停，看了一半的不算数")
    void aLongTextIsReadInParts() {
        String filler = "双方就履行事宜另行协商。".repeat(2_500);
        assertTrue(backed("《民法典》第585条", "适用《民法典》。" + filler + "第五百八十五条"));
        for (int pad = 19_990; pad <= 20_000; pad++) assertTrue(backed("《合同编通则解释》第65条", "字".repeat(pad) + "《合同编通则解释》第六十五条"), "at a border: " + pad);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        assertNull(LegalSourceCheck.collect("《民法典》第585条" + filler, false, () -> asked.incrementAndGet() > 1), "stopped inside one text");
        assertEquals(2, asked.get());
    }

    @Test
    @DisplayName("整段 JSON 是给程序读的")
    void machineReadAnswers() {
        assertTrue(LegalSourceCheck.machineRead("```json\n{\"a\":\"《民法典》第585条\"}\n```"));
        assertTrue(LegalSourceCheck.machineRead("[{\"a\":1}]"));
        assertFalse(LegalSourceCheck.machineRead("按《民法典》第585条。"));
    }

    @Test
    @DisplayName("提醒的文字：三种语言、最多五处、只在写入的文件里出现的另注")
    void theSentence() {
        assertEquals("未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。（《民法典》第585条、年利率24%）",
                AssignmentTexts.legalSourceNotice("可以酌减。", List.of("《民法典》第585条", "年利率24%"), List.of("年利率24%")));
        assertTrue(AssignmentTexts.legalSourceNotice("可以酌减。", List.of(), List.of("解释第65条")).endsWith("（解释第65条（写入的文件里））"));
        assertTrue(AssignmentTexts.legalSourceNotice("可以酌減，請確認。", List.of("年利率24%"), List.of()).startsWith("未核實："));
        assertEquals("Not verified: no source was found in the files that could be read or in legal database results for these provisions or rates. Please check them before use. (24%; Section 5 of the Trade Union Act (in the written file))",
                AssignmentTexts.legalSourceNotice("The rate is high.", List.of("24%"), List.of("Section 5 of the Trade Union Act")));
        assertTrue(AssignmentTexts.legalSourceNotice("可以酌减。", List.of("a1", "a2", "a3", "a4", "a5", "a6"), List.of()).endsWith("（a1、a2、a3、a4、a5等）"));
        assertTrue(AssignmentTexts.legalSourceNotice("可以酌减。", java.util.Collections.nCopies(6, "长".repeat(200)), List.of()).length() < 300, "the report line holds 1000 characters");
    }

    @Test
    @DisplayName("PR #2872 & #3071：get_law_article 正文里偶然提到的别条不算查到；英文裸大条号、长0结果回执、自称经核实同时写其他条文未核实")
    void incidentalCrossReferenceBareEnArticleAndLongZeroResult() throws Exception {
        // 1. 查第584条返回的正文偶然提到第五百八十五条：584 算出处，585 不算出处；正文里的利率仍算
        String args584 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}";
        var doc584 = LegalSourceCheck.fromDatabase("get_law_article", args584,
                // #2924 r11 BLOCKING 1：输入补上回执里这一条的法名抬头，断言不变
                "《中华人民共和国民法典》第五百八十四条 当事人一方不履行合同义务造成损失的，损失赔偿额应当相当于因违约所造成的损失（参见第五百八十五条），年利率不超过24%。");
        assertNotNull(doc584);
        assertTrue(backed("《民法典》第584条", doc584));
        assertTrue(backed("年利率24%", doc584));
        assertFalse(backed("《民法典》第585条", doc584), "584正文里偶然提到的585不能当成585的权威出处");

        // 2. 录好的法宝回复：get_article.raw 算出处，get_article_notfound.raw 与超400字0结果回执都不算
        String foundRaw = java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw"));
        String foundText = cn.hutool.json.JSONUtil.parseObj(foundRaw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        var foundDoc = LegalSourceCheck.fromDatabase("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", foundText);
        assertNotNull(foundDoc);
        assertTrue(backed("《民法典》第1082条", foundDoc));

        String notFoundRaw = java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article_notfound.raw"));
        String notFoundText = cn.hutool.json.JSONUtil.parseObj(notFoundRaw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", notFoundText));

        String longZero = "【北大法宝案例检索】\n检索词：违约金酌减\n本次检索共返回 0 条案例。\n" + "说明文字。".repeat(120);
        assertTrue(longZero.length() > 400);
        assertNull(LegalSourceCheck.fromDatabase("case_search", "{\"query\":\"违约金酌减\"}", longZero));

        // 3. 英文裸大条号（>=100）要核对；合同里的裸条号不误报
        noted("Under Article 585, excessive liquidated damages may be reduced.", "Article 585");
        assertEquals(List.of(), named("Under Article 120 of the Agreement, the dispute goes to arbitration."));

        // 4. 同一句里既写「经核实」又写「其他条文未核实」时，不能当成诚实标了未核实而跳过
        noted("经核实，按《民法典》第585条可以酌减（其他条文未核实）。", "《民法典》第585条");
    }

    @org.junit.jupiter.api.Test
    void longPlainTextNotFoundIsJudgedByItsFirstLine() {
        // dev-board#3050：超过400字的纯文本「查无」回执，查无一词落在首行第30字之后时也不能当出处
        String args = "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}";
        String longNotFound = "关于您本次查询的《中华人民共和国民法典》第9999条，经检索北大法宝法规库，未找到对应条文。\n"
                + "以下为检索说明：法规库收录现行有效的法律、行政法规与司法解释。".repeat(20);
        assertTrue(longNotFound.length() >= 400);
        assertTrue(longNotFound.indexOf("未找到") > 30);
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", args, longNotFound));

        // 正文找到了，后文才出现「未找到」字样的，仍然算出处
        // #2924 r11 BLOCKING 1：单条查询的法名取自回执里这一条的抬头（真实回执 get_article.raw 就带），输入补上抬头，断言不变
        String longFound = "《中华人民共和国民法典》第一千零八十二条 女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚。\n"
                + "（条文说明：本条在法规库中未找到修订记录。）".repeat(20);
        var doc = LegalSourceCheck.fromDatabase("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", longFound);
        assertNotNull(doc);
    }
}

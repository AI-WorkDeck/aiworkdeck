// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3072：查到的条文和 AI 回答写的内容对不上时提示用户（先红后绿，宁可少报绝不误报）。 */
class LawArticleContentCheckTest {
    // #2924 r11 BLOCKING 1：get_law_article 回执要写明「《法名》第N条」才算查到，下列桩回执补上了法名抬头，断言不变。

    private static String recorded1082() throws Exception {
        String raw = Files.readString(Path.of("src/test/resources/pkulaw/2026-11/get_article.raw"));
        return cn.hutool.json.JSONUtil.parseObj(raw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
    }

    private static LawArticleContentCheck with1082() throws Exception {
        LawArticleContentCheck check = new LawArticleContentCheck();
        check.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true, recorded1082());
        return check;
    }

    @Test
    @DisplayName("直接引用的条文原话被改字或张冠李戴：必须提示并点名条号")
    void alteredVerbatimQuotesAreFlagged() throws Exception {
        LawArticleContentCheck check = with1082();

        // 1. 原话意思写反（「不得」改成「可以」）
        String reversed = "《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方可以提出离婚。”";
        var m1 = check.findMismatches(reversed);
        assertFalse(m1.isEmpty(), "原话被改字必须提示");
        assertEquals(LawArticleContentCheck.Kind.QUOTE, m1.get(0).kind());
        String n1 = check.notice(reversed);
        assertTrue(n1.contains("1082") && n1.contains("原话"), n1);
        assertFalse(n1.contains("已核对") || n1.contains("已核实"), n1);

        // 2. 把别的条文（违约金）安在第1082条头上（0.99.0 实跑真事故）
        String wrongArticleBody = "《民法典》第1082条规定：“当事人可以约定一方违约时应当支付一定数额的违约金。”";
        var m2 = check.findMismatches(wrongArticleBody);
        assertFalse(m2.isEmpty(), "给假原文加引号必须提示");
        assertTrue(check.notice(wrongArticleBody).contains("1082"));

        // 3. 原话里的期限被改字
        String alteredDurationInQuote = "《民法典》第1082条原文为「女方在怀孕期间、分娩后两年内，男方不得提出离婚。」";
        assertFalse(check.findMismatches(alteredDurationInQuote).isEmpty(), "引号里期限改字必须提示");

        // 4. 省略号后半段被改字
        String alteredAfterEllipsis = "《民法典》第1082条规定：“女方在怀孕期间……男方可以随时提出离婚。”";
        assertFalse(check.findMismatches(alteredAfterEllipsis).isEmpty(), "省略号节选但文字被改必须提示");

        // 5. 英文直接引用与查到的英文条文不符
        LawArticleContentCheck enCheck = new LawArticleContentCheck();
        enCheck.noteToolResult("get_law_article", "{\"title\":\"Civil Code\",\"number\":\"585\"}", true,
                "Article 585 The parties may agree that when one party breaches the contract, it shall pay a certain amount of liquidated damages.");
        String enWrong = "Article 585 of the Civil Code reads: \"The parties may agree to pay a fixed penalty that can never be adjusted by any court.\"";
        assertFalse(enCheck.findMismatches(enWrong).isEmpty(), "Altered English quote must be flagged");
        String enNotice = enCheck.notice(enWrong);
        assertTrue(enNotice.contains("585") && enNotice.toLowerCase(java.util.Locale.ROOT).contains("quoted"), enNotice);
    }

    @Test
    @DisplayName("写明的数字或期限（比例、倍数、天数、月数、年数、金额）与原文不符：必须提示并说清哪里不一样")
    void wrongNumbersAndDurationsAreFlagged() throws Exception {
        LawArticleContentCheck check1082 = with1082();

        // 年数写错（原文一年 -> 写成两年）
        String wrongYears = "《民法典》第1082条规定，女方分娩后两年内男方不得提出离婚。";
        var ym = check1082.findMismatches(wrongYears);
        assertFalse(ym.isEmpty(), "年数写错必须提示");
        String yn = check1082.notice(wrongYears);
        assertTrue(yn.contains("1082") && yn.contains("两年") && yn.contains("一年"), yn);

        // 月数写错（原文六个月 -> 写成3个月）
        String wrongMonths = "根据《民法典》第1082条，终止妊娠后3个月内男方不得提出离婚。";
        assertFalse(check1082.findMismatches(wrongMonths).isEmpty(), "月数写错必须提示");
        assertTrue(check1082.notice(wrongMonths).contains("3个月"));

        // 英文期限写错（对照中文原文一年/六个月）
        String enWrongYears = "Under Article 1082 of the Civil Code, the husband may not file for divorce within 2 years after childbirth.";
        assertFalse(check1082.findMismatches(enWrongYears).isEmpty(), "English wrong duration must be flagged");
        String enNotice = check1082.notice(enWrongYears);
        assertTrue(enNotice.contains("1082") && enNotice.contains("2 years"), enNotice);

        // 天数写错（民诉法第171条原文十五日 -> 写成30日）
        LawArticleContentCheck cpl = new LawArticleContentCheck();
        cpl.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民事诉讼法\",\"number\":\"171\"}", true,
                "《中华人民共和国民事诉讼法》第一百七十一条 当事人不服地方人民法院第一审判决的，有权在判决书送达之日起十五日内向上一级人民法院提起上诉。");
        String wrongDays = "《民事诉讼法》第171条规定，不服一审判决的上诉期限为30日。";
        assertFalse(cpl.findMismatches(wrongDays).isEmpty(), "天数写错必须提示");
        String dn = cpl.notice(wrongDays);
        assertTrue(dn.contains("171") && dn.contains("30日") && dn.contains("十五日"), dn);

        // 比例写错（合同编通则解释第65条原文百分之三十 -> 写成50%）
        LawArticleContentCheck interp = new LawArticleContentCheck();
        interp.noteToolResult("get_law_article", "{\"title\":\"最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释\",\"number\":\"65\"}", true,
                "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释》第六十五条 当事人主张约定的违约金过分高于违约造成的损失，请求予以适当减少的……约定的违约金超过造成损失的百分之三十的，一般可以认定为民法典第五百八十五条第二款规定的“过分高于造成的损失”。");
        String wrongPct = "《合同编通则解释》第65条规定，约定的违约金超过造成损失的50%的，一般可认定为过分高于。";
        assertFalse(interp.findMismatches(wrongPct).isEmpty(), "比例写错必须提示");
        String pn = interp.notice(wrongPct);
        assertTrue(pn.contains("65") && pn.contains("50%") && pn.contains("百分之三十"), pn);

        // 倍数写错（劳动合同法第82条原文二倍 -> 写成三倍）
        LawArticleContentCheck labor = new LawArticleContentCheck();
        labor.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国劳动合同法\",\"number\":\"82\"}", true,
                "《中华人民共和国劳动合同法》第八十二条 用人单位自用工之日起超过一个月不满一年未与劳动者订立书面劳动合同的，应当向劳动者每月支付二倍的工资。");
        String wrongMult = "《劳动合同法》第82条规定，超过一个月未订立书面劳动合同的，应当每月支付三倍工资。";
        assertFalse(labor.findMismatches(wrongMult).isEmpty(), "倍数写错必须提示");
        String mn = labor.notice(wrongMult);
        assertTrue(mn.contains("82") && mn.contains("三倍") && mn.contains("二倍"), mn);

        // 编造原文根本没有的金额上限（民法典第585条）
        LawArticleContentCheck art585 = new LawArticleContentCheck();
        art585.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，也可以约定因违约产生的损失赔偿额的计算方法。");
        String fabricatedCap = "《民法典》第585条规定，违约金最高不得超过50万元。";
        assertFalse(art585.findMismatches(fabricatedCap).isEmpty(), "编造法条金额上限必须提示");
        String an = art585.notice(fabricatedCap);
        assertTrue(an.contains("585") && an.contains("50万元"), an);
    }

    @Test
    @DisplayName("不该提示的正当情形：正确引用、省略号节选、标点全半角繁简差异、中阿数字与单位换算、新旧版本、短词、案情数字、截断原文")
    void validExcerptsFormatDifferencesVersionsAndCaseFactsAreNeverFlagged() throws Exception {
        LawArticleContentCheck check1082 = with1082();

        // 1. 原话正确引用 + 省略号节选 + 标点/全半角/空格/繁体不同
        for (String ok : List.of(
                "《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚；但是，女方提出离婚或者人民法院认为确有必要受理男方离婚请求的除外。”",
                "《民法典》第1082条规定：“女方在怀孕期间……男方不得提出离婚”",
                "《民法典》第1082条规定：“女方在怀孕期间...男方不得提出离婚；但是，女方提出离婚……除外。”",
                "《民法典》第1082条规定：“女方在怀孕期间（略）男方不得提出离婚。”",
                "《民法典》第1082条规定：\"女方在怀孕期间, 分娩后1年内或者终止妊娠后6个月内, 男方不得提出离婚.\"",
                "《民法典》第1082條規定：「女方在懷孕期間、分娩後一年內或者終止妊娠後六個月內，男方不得提出離婚。」",
                // 中文数字 vs 阿拉伯数字、单位等价（1年=12个月，6个月=半年）
                "《民法典》第1082条规定，分娩后1年内或终止妊娠后6个月内，男方不得提出离婚。",
                "《民法典》第1082条规定，分娩后12个月内或终止妊娠后半年内，男方不得提出离婚。",
                "Under Article 1082 of the Civil Code, the husband may not file for divorce within 1 year after childbirth or 6 months after termination of pregnancy.",
                // 引号里只是短概念词，不是引条文原话
                "《民法典》第1082条确立了「离婚限制」规则。",
                // 纯转述无引号无数字
                "《民法典》第1082条保护孕期、哺乳期及终止妊娠后一定期限内女方的婚姻权益。",
                // 施行日期、款项号、本案案情事实时间
                "《民法典》第1082条（2021年1月1日施行）第1款规定，女方在怀孕期间男方不得提出离婚。",
                "根据《民法典》第1082条，本案女方于3个月前分娩，男方现不得提出离婚。")) {
            assertEquals(List.of(), check1082.findMismatches(ok), "不应误报：" + ok);
            assertEquals("", check1082.notice(ok), "不应出提示：" + ok);
        }

        // 2. 中文数字 vs 阿拉伯数字 + 单位同义（15天=十五日，30%=百分之三十，2倍/两倍=二倍）
        LawArticleContentCheck cpl = new LawArticleContentCheck();
        cpl.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民事诉讼法\",\"number\":\"171\"}", true,
                "《中华人民共和国民事诉讼法》第一百七十一条 当事人不服地方人民法院第一审判决的，有权在判决书送达之日起十五日内向上一级人民法院提起上诉。");
        assertEquals(List.of(), cpl.findMismatches("《民事诉讼法》第171条规定，判决的上诉期为15天。"));

        LawArticleContentCheck interp = new LawArticleContentCheck();
        interp.noteToolResult("get_law_article", "{\"title\":\"最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释\",\"number\":\"65\"}", true,
                "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释》第六十五条 约定的违约金超过造成损失的百分之三十的，一般可以认定为过分高于造成的损失。");
        assertEquals(List.of(), interp.findMismatches("《合同编通则解释》第65条规定，违约金超过造成损失的30%即可认定为过分高于。"));

        LawArticleContentCheck labor = new LawArticleContentCheck();
        labor.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国劳动合同法\",\"number\":\"82\"}", true,
                "《中华人民共和国劳动合同法》第八十二条 超过一个月不满一年未与劳动者订立书面劳动合同的，应当向劳动者每月支付二倍的工资。");
        assertEquals(List.of(), labor.findMismatches("《劳动合同法》第82条规定，超过1个月不满1年未签书面劳动合同的，应当每月支付2倍工资。"));
        assertEquals(List.of(), labor.findMismatches("《劳动合同法》第82条规定，应当每月支付两倍工资。"));

        // 3. 本案合同金额/利率与法条同句出现，不能把案情金额误当成法条规定
        LawArticleContentCheck art585 = new LawArticleContentCheck();
        art585.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。");
        for (String caseFact : List.of(
                "本案合同约定违约金50万元，按《民法典》第585条可以请求法院酌减。",
                "按《民法典》第585条，本案合同约定的每日千分之三（年利率109.5%）和50万元违约金可能过高。",
                "依据《民法典》第585条，甲方主张的30万元违约金存在被调低风险。",
                "按《民法典》第585条，违约金属于「过分高于」情形可请求酌减。")) {
            assertEquals(List.of(), art585.findMismatches(caseFact), "案情数字/短词不应误报：" + caseFact);
        }

        // 4. 同一条有新旧两个版本（2018 修正 & 2023 修订）：命中任一版本都不误报；仅查了新版但回答明确引用旧版年份时保守不报
        LawArticleContentCheck versions = new LawArticleContentCheck();
        versions.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国公司法(2023修订)\",\"number\":\"47\"}", true,
                "《中华人民共和国公司法(2023修订)》第四十七条 全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。");
        versions.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国公司法(2018修正)\",\"number\":\"47\"}", true,
                "《中华人民共和国公司法(2018修正)》第四十七条 董事会对股东会负责，行使下列职权……");
        assertEquals(List.of(), versions.findMismatches("《公司法》第47条规定，股东认缴出资应自公司成立之日起5年内缴足。"));
        assertEquals(List.of(), versions.findMismatches("《公司法》(2018修正)第47条规定：“董事会对股东会负责，行使下列职权……”"));

        LawArticleContentCheck onlyNew = new LawArticleContentCheck();
        onlyNew.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国公司法(2023修订)\",\"number\":\"47\"}", true,
                "《中华人民共和国公司法(2023修订)》第四十七条 全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。");
        assertEquals(List.of(), onlyNew.findMismatches("《公司法》(2018修正)第47条规定，出资期限为三年。"),
                "明确注明了未查到的旧版本年份时，不能拿新版本原文误报");

        // 5. 同句引用两条，其中一条未查到（或数字在另一条里）：宁可少报
        LawArticleContentCheck both = new LawArticleContentCheck();
        both.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定违约金。");
        both.noteToolResult("get_law_article", "{\"title\":\"最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释\",\"number\":\"65\"}", true,
                "《最高人民法院关于适用〈中华人民共和国民法典〉合同编通则若干问题的解释》第六十五条 约定的违约金超过造成损失的百分之三十的，一般可以认定为过分高于造成的损失。");
        assertEquals(List.of(), both.findMismatches("根据《民法典》第585条及《合同编通则解释》第65条，违约金超过造成损失的30%一般可认定为过分高于。"));

        LawArticleContentCheck only585 = new LawArticleContentCheck();
        only585.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true,
                "《中华人民共和国民法典》第五百八十五条 当事人可以约定违约金。");
        assertEquals(List.of(), only585.findMismatches("根据《民法典》第585条及《合同编通则解释》第65条，违约金超过造成损失的30%一般可认定为过分高于。"),
                "同句含未查到的另一条时不能把它的数字算成已查条文的错误");

        // 6. 被截断的工具输出：原文不全，保守不报
        LawArticleContentCheck truncated = new LawArticleContentCheck();
        truncated.noteToolResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true,
                "《中华人民共和国民法典》第一千零八十二条 女方在怀孕期间……\n[内容截断，未读取后续部分]");
        assertEquals(List.of(), truncated.findMismatches("《民法典》第1082条规定，分娩后两年内男方不得提出离婚。"));

        // 7. 纠偏否定句（「并非两年」「不是30日」「not 2 years」）：不能把纠偏里否定的错数误报成回答写错
        assertEquals(List.of(), check1082.findMismatches("《民法典》第1082条规定的是分娩后一年内，而非两年，男方不得提出离婚。"));
        assertEquals(List.of(), check1082.findMismatches("Under Article 1082 of the Civil Code, the limit is 1 year, not 2 years."));

        // 8. 裸条号（第1082条）在唯一匹配查到条文时同样抓错；不误报正确写法
        assertFalse(check1082.findMismatches("第1082条规定，分娩后两年内男方不得提出离婚。").isEmpty(), "裸大条号唯一匹配时应抓出错期限");
        assertEquals(List.of(), check1082.findMismatches("第1082条规定，分娩后1年内男方不得提出离婚。"));
    }

    private static LawArticleContentCheck withReviewFixtures(String keys) {
        java.util.Map<String, String[]> fixtures = java.util.Map.ofEntries(
                java.util.Map.entry("1082", new String[]{"中华人民共和国民法典", "1082", "第一千零八十二条",
                        "女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚；但是，女方提出离婚或者人民法院认为确有必要受理男方离婚请求的除外。"}),
                java.util.Map.entry("585", new String[]{"中华人民共和国民法典", "585", "第五百八十五条",
                        "当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，也可以约定因违约产生的损失赔偿额的计算方法。\n约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加；约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。\n当事人就迟延履行约定违约金的，违约方支付违约金后，还应当履行债务。"}),
                java.util.Map.entry("577", new String[]{"中华人民共和国民法典", "577", "第五百七十七条",
                        "当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。"}),
                java.util.Map.entry("188", new String[]{"中华人民共和国民法典", "188", "第一百八十八条",
                        "向人民法院请求保护民事权利的诉讼时效期间为三年。法律另有规定的，依照其规定。\n诉讼时效期间自权利人知道或者应当知道权利受到损害以及义务人之日起计算。法律另有规定的，依照其规定。但是，自权利受到损害之日起超过二十年的，人民法院不予保护，有特殊情况的，人民法院可以根据权利人的申请决定延长。"}),
                java.util.Map.entry("586", new String[]{"中华人民共和国民法典", "586", "第五百八十六条",
                        "当事人可以约定一方向对方给付定金作为债权的担保。定金合同自实际交付定金时成立。\n定金的数额由当事人约定；但是，不得超过主合同标的额的百分之二十，超过部分不产生定金的效力。实际交付的定金数额多于或者少于约定数额的，视为变更约定的定金数额。"}),
                java.util.Map.entry("65", new String[]{"最高人民法院关于适用《中华人民共和国民法典》合同编通则若干问题的解释", "65", "第六十五条",
                        "当事人主张约定的违约金过分高于违约造成的损失，请求予以适当减少的，人民法院应当以民法典第五百八十四条规定的损失为基础，兼顾合同主体、交易类型、合同的履行情况、当事人的过错程度、履约背景等因素，遵循公平原则和诚信原则进行衡量，并作出裁判。\n约定的违约金超过造成损失的百分之三十的，人民法院一般可以认定为过分高于造成的损失。\n恶意违约的当事人一方请求减少违约金的，人民法院一般不予支持。"}),
                java.util.Map.entry("lc19", new String[]{"中华人民共和国劳动合同法", "19", "第十九条",
                        "劳动合同期限三个月以上不满一年的，试用期不得超过一个月；劳动合同期限一年以上不满三年的，试用期不得超过二个月；三年以上固定期限和无固定期限的劳动合同，试用期不得超过六个月。\n同一用人单位与同一劳动者只能约定一次试用期。"}),
                java.util.Map.entry("lc47", new String[]{"中华人民共和国劳动合同法", "47", "第四十七条",
                        "经济补偿按劳动者在本单位工作的年限，每满一年支付一个月工资的标准向劳动者支付。六个月以上不满一年的，按一年计算；不满六个月的，向劳动者支付半个月工资的经济补偿。\n劳动者月工资高于用人单位所在直辖市、设区的市级人民政府公布的本地区上年度职工月平均工资三倍的，向其支付经济补偿的标准按职工月平均工资三倍的数额支付，向其支付经济补偿的年限最高不超过十二年。"}),
                java.util.Map.entry("ms171", new String[]{"中华人民共和国民事诉讼法", "171", "第一百七十一条",
                        "当事人不服地方人民法院第一审判决的，有权在判决书送达之日起十五日内向上一级人民法院提起上诉。\n当事人不服地方人民法院第一审裁定的，有权在裁定书送达之日起十日内向上一级人民法院提起上诉。"}),
                java.util.Map.entry("xb55", new String[]{"中华人民共和国消费者权益保护法", "55", "第五十五条",
                        "经营者提供商品或者服务有欺诈行为的，应当按照消费者的要求增加赔偿其受到的损失，增加赔偿的金额为消费者购买商品的价款或者接受服务的费用的三倍；增加赔偿的金额不足五百元的，为五百元。法律另有规定的，依照其规定。"}),
                java.util.Map.entry("gs47", new String[]{"中华人民共和国公司法(2023修订)", "47", "第四十七条",
                        "有限责任公司的注册资本为在公司登记机关登记的全体股东认缴的出资额。全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起五年内缴足。"}));
        LawArticleContentCheck check = new LawArticleContentCheck();
        for (String k : keys.split(",")) {
            String[] v = fixtures.get(k);
            check.noteToolResult("get_law_article", "{\"title\":\"" + v[0] + "\",\"number\":\"" + v[1] + "\"}", true,
                    "《" + v[0] + "》" + v[2] + "（现行有效）\n施行日期：2021-01-01\n\n" + v[2] + " " + v[3]
                            + "\n\ngid：aa00daaeb5a4fe4ebdfb\nhttps://www.pkulaw.com/chl/aa00.html?way=mcp#tiao_1\n\nrequest_id: 6ac6baa8-ba1d-4daa-9520-35f6b364f99b");
        }
        return check;
    }

    @Test
    @DisplayName("PR #2896 复核全量三批不该提示（81+27+12）与两批该提示（34+18）：误报<=5、漏报<=10且关键反例全过")
    void reviewRegressionBatchesStayWithinStrictFalsePositiveAndMissBounds() {
        List<String[]> negBatch1 = List.of(
                new String[]{"585", "《民法典》第585条第二款规定：“约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。”"},
                new String[]{"585", "《民法典》第585条第2款：“约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加；约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少”。"},
                new String[]{"585", "《民法典》第585条规定，“约定的违约金过分高于造成的损失的”，法院可以“根据当事人的请求予以适当减少”。"},
                new String[]{"585", "**《民法典》第五百八十五条**规定：\n\n> 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，也可以约定因违约产生的损失赔偿额的计算方法。"},
                new String[]{"585", "《民法典》第585条规定：\n“当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，也可以约定因违约产生的损失赔偿额的计算方法。\n约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加。”"},
                new String[]{"585", "《民法典》第585条规定：“第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金”。"},
                new String[]{"585", "《民法典》第585条规定：“第五百八十五条 【违约金】当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金”。"},
                new String[]{"585", "《民法典》第585条规定：“……约定的违约金过分高于造成的损失的……可以根据当事人的请求予以适当减少……”"},
                new String[]{"585", "《民法典》第585条规定：“当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，……当事人就迟延履行约定违约金的，违约方支付违约金后，还应当履行债务。”"},
                new String[]{"585", "《民法典》第585条规定：“约定的违约金**过分高于**造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。”"},
                new String[]{"585", "《民法典》第585条规定：“约定的违约金过分高于造成的损失的，人民法院[或者仲裁机构]可以根据当事人的请求予以适当减少。”"},
                new String[]{"585", "《民法典》第585条规定：“（一）当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金”。"},
                new String[]{"585", "《民法典》第585条规定：“约定的违约金低于造成的损失的，……予以增加；约定的违约金过分高于造成的损失的，……予以适当减少。”"},
                new String[]{"585", "《民法典》第585条规定：“约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加；”“约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。”"},
                new String[]{"188", "《民法典》第188条规定：“向人民法院请求保护民事权利的诉讼时效期间为3年。”"},
                new String[]{"1082", "《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内或者终止妊娠后6个月内，男方不得提出离婚。”"},
                new String[]{"1082", "《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内\n或者终止妊娠后六个月内，　男方不得提出离婚”。"},
                new String[]{"585", "根据《民法典》第585条，建议将合同第8条改为：“任何一方逾期付款的，每逾期一日应按未付金额的万分之五支付违约金。”"},
                new String[]{"585", "《民法典》第585条允许约定违约金，你方合同写的是“逾期交货超过三十日的甲方有权解除合同并要求赔偿”，可以保留。"},
                new String[]{"585", "《民法典》第585条规定了违约金调整规则，最高法在判决中认为“违约金的性质以补偿为主、以惩罚为辅，应当综合衡量”。"},
                new String[]{"585", "依据《民法典》第585条，对方律师可能会主张“违约金过高，应按实际损失的一定比例予以调低处理”。"},
                new String[]{"585", "《民法典》第585条是违约金条款，司法实践称之为“以补偿性为主、惩罚性为辅的违约金制度设计”。"},
                new String[]{"585", "按《民法典》第585条，诉讼请求可以写：“判令被告向原告支付违约金并承担本案全部诉讼费用”。"},
                new String[]{"585", "《民法典》第585条规定，违约金过高可以调低。合同第十二条约定：“乙方迟延交付的，应按合同总价的百分之二十支付违约金。”"},
                new String[]{"585", "合同约定“乙方迟延交付的，应按合同总价的百分之二十支付违约金”（《民法典》第585条允许当事人作此约定）。"},
                new String[]{"585", "对方主张“合同约定的违约金明显过高应当全部予以免除”，但《民法典》第585条只允许适当减少。"},
                new String[]{"585", "《民法典》第585条的意思是“违约金可以事先约定，过高过低都可以请法院调整”。"},
                new String[]{"585", "《民法典》第585条，通俗地说就是“说好赔多少就赔多少，但太离谱的法院可以改”。"},
                new String[]{"585,65", "《民法典》第585条规定违约金过高可以调减，合同编通则解释第65条进一步明确“约定的违约金超过造成损失的百分之三十的，人民法院一般可以认定为过分高于造成的损失”。"},
                new String[]{"585", "《民法典》第585条规定违约金过高可以调减，《全国法院民商事审判工作会议纪要》第50条进一步明确“认定约定违约金是否过高，一般应当以损失为基础进行判断”。"},
                new String[]{"585", "《民法典》第585条规定违约金过高可以调减，《九民纪要》也提到“认定约定违约金是否过高，一般应当以损失为基础进行判断”。"},
                new String[]{"585", "《民法典》第585条不能写成“违约金一律不得超过合同总价款的百分之三十”，那是误传。"},
                new String[]{"585", "网上流传《民法典》第585条规定“违约金不得超过合同总价款的百分之三十”，这是错的，原文没有这个数字。"},
                new String[]{"585", "您问《民法典》第585条是否规定“违约金不得超过合同总价款的百分之三十”，查到的原文没有这句话。"},
                new String[]{"585", "根据《民法典》第585条，违约金过高可以请求调低，司法实践中一般以超过实际损失的30%作为判断标准。"},
                new String[]{"585", "《民法典》第585条规定违约金过高可以调减，实务中超过损失30%的一般会被认定为过高。"},
                new String[]{"585", "根据《民法典》第585条，建议违约金比例设为每日万分之五，或者总价的10%。"},
                new String[]{"585", "根据《民法典》第585条，建议您在15日内发出催告函。"},
                new String[]{"577", "根据《民法典》第577条，您可以要求对方继续履行，建议先给对方7天宽限期。"},
                new String[]{"577", "依据《民法典》第577条，对方应承担违约责任；起诉要注意三年诉讼时效。"},
                new String[]{"577", "根据《民法典》第577条，对方逾期交货45天，已构成违约。"},
                new String[]{"577", "根据《民法典》第577条，对方拖欠货款12万元，应当赔偿损失。"},
                new String[]{"577", "根据《民法典》第577条，您可以要求对方支付剩余的20万元货款。"},
                new String[]{"577", "根据《民法典》第577条，对方迟延三个月交房，应当承担违约责任。"},
                new String[]{"577", "根据《民法典》第577条，您可以主张退还已付的30%定金。"},
                new String[]{"188", "根据《民法典》第188条，普通诉讼时效为三年，您的债权2024年3月到期，还剩1年。"},
                new String[]{"188", "根据《民法典》第188条，时效自权利人知道之日起算3年，最长不超过20年。"},
                new String[]{"188", "根据《民法典》第188条，诉讼时效是三年，而不是以前的两年。"},
                new String[]{"188", "根据《民法典》第188条，诉讼时效已由原来的两年改为三年。"},
                new String[]{"188", "根据《民法典》第188条，三年时效届满前发函可以中断，重新计算三年，所以建议每两年发一次催款函。"},
                new String[]{"188", "根据《民法典》第188条，诉讼时效期间为三年（《民法通则》原规定为二年）。"},
                new String[]{"586", "《民法典》第586条规定，定金不得超过主合同标的额的20%，本合同总价100万元，定金最多20万元。"},
                new String[]{"586", "《民法典》第586条规定定金不得超过标的额的五分之一。"},
                new String[]{"586", "《民法典》第586条规定，定金不得超过主合同标的额的20%，即100万元的合同最多收20万元。"},
                new String[]{"lc19", "《劳动合同法》第19条规定，三年以上固定期限合同试用期不得超过6个月。"},
                new String[]{"lc19", "《劳动合同法》第19条规定，合同期限1年以上不满3年的，试用期不得超过两个月，公司约定了4个月，超出2个月。"},
                new String[]{"lc19", "根据《劳动合同法》第19条，两年期合同试用期最长两个月，公司写的3个月违法。"},
                new String[]{"lc47", "根据《劳动合同法》第47条，工作5年8个月应按6年计算，支付6个月工资。"},
                new String[]{"lc47", "根据《劳动合同法》第47条，您工作了4年3个月，经济补偿为4.5个月工资。"},
                new String[]{"lc47", "《劳动合同法》第47条规定，经济补偿按每满一年支付一个月工资计算，您在职五年，可得五个月工资。"},
                new String[]{"lc47", "依据《劳动合同法》第47条，经济补偿为N，即36000元。"},
                new String[]{"ms171", "《民事诉讼法》第171条规定，对判决的上诉期是十五天，对裁定是10天。"},
                new String[]{"ms171", "根据《民事诉讼法》第171条，您在1月5日收到判决，应在15日内即1月20日前上诉。"},
                new String[]{"ms171", "根据《民事诉讼法》第171条，您已收到判决8天，还剩7天可以上诉。"},
                new String[]{"ms171", "根据《民事诉讼法》第171条，上诉期为15日，涉外当事人可以延长到30日。"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定，欺诈的退一赔三，最低赔500元。"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定，惩罚性赔偿为价款的3倍，不足500元的按500元，您花了2000元，可以要求6000元。"},
                new String[]{"xb55", "根据《消费者权益保护法》第55条，您可以要求赔偿6000元。"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定赔偿价款的三倍，加上退款一共是4倍。"},
                new String[]{"gs47", "《公司法》第47条规定五年内缴足；修订前的《公司法》第47条是董事会职权，规定：“董事会对股东会负责，行使下列职权”。"},
                new String[]{"gs47", "旧《公司法》第47条规定：“董事会对股东会负责，行使下列职权”。"},
                new String[]{"gs47", "2018年《公司法》第47条规定：“董事会会议由董事长召集和主持；董事长不能履行职务的由副董事长召集和主持”。"},
                new String[]{"gs47", "原《公司法》第四十七条规定，董事会每年度至少召开两次。"},
                new String[]{"gs47", "修正前的《公司法》第47条规定，出资应在两年内缴足。"},
                new String[]{"gs47", "根据《公司法》第47条，五年内缴足；存量公司过渡期为3年，至2027年6月30日。"},
                new String[]{"gs47", "《公司法》（2018年修正）第47条规定，出资期限为两年。"},
                new String[]{"ms171", "《民事诉讼法》（2021修正）第171条规定：“当事人不服地方人民法院第一审判决的，有权在判决书送达之日起十五日内向上一级人民法院提起上诉。”"},
                new String[]{"1082", "Article 1082 of the Civil Code provides that \"the husband may not file for divorce during the wife's pregnancy or within one year after childbirth\"."},
                new String[]{"1082", "Article 1082 of the Civil Code states: \"A husband may not file for divorce during his wife's pregnancy, within one year after his wife delivers, or within six months after termination of her pregnancy.\""},
                new String[]{"585", "Under Article 585 of the Civil Code, courts generally treat liquidated damages above 30% of the loss as excessive in practice."},
                new String[]{"577", "Under Article 577 of the Civil Code, you can claim damages; we suggest giving the seller 7 days to cure."});

        List<String[]> negBatch2 = List.of(
                new String[]{"585", "关于违约金调整，《民法典》第五百八十五条第二款明确：“约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。”因此您有权申请调低。"},
                new String[]{"585", "1. **违约金过高**：依据《民法典》第585条，可向法院申请调减，需准备损失证据。对方合同里写的“每逾期一日按合同总额千分之五计收违约金”明显偏高。"},
                new String[]{"585", "依据《民法典》第585条，催告函可以这样写：“请贵司于收到本函之日起七日内支付全部欠款及违约金，否则我方将提起诉讼。”"},
                new String[]{"585", "《民法典》第585条与合同第9条“任何一方违约应向守约方支付合同总价百分之十的违约金”并不冲突。"},
                new String[]{"585", "法院通常依《民法典》第585条，把违约金调到损失的1.3倍左右。"},
                new String[]{"577", "《民法典》第577条规定了违约责任，对方晚交货两个月，您可以要求赔偿。"},
                new String[]{"577", "按照《民法典》第577条，对方应赔偿您的损失8万元。"},
                new String[]{"577", "依据《民法典》第577条，卖方逾期交付60天，买方可以要求其承担违约责任。"},
                new String[]{"188", "《民法典》第188条规定的三年时效，从您知道对方不还钱那天起算；借条是2022年5月写的，已经过去四年多。"},
                new String[]{"188", "根据《民法典》第一百八十八条，诉讼时效为三年，超过二十年的不予保护。"},
                new String[]{"188", "按《民法典》第188条，三年时效从2024年6月1日起算，到2027年5月31日届满。"},
                new String[]{"586", "依据《民法典》第586条，定金不能超过货款的20%；贵司收了30%，超出的10%不算定金。"},
                new String[]{"586", "根据《民法典》第586条，50万元的合同，定金上限是10万元。"},
                new String[]{"lc19", "按《劳动合同法》第19条，签两年合同，试用期不能超过两个月。"},
                new String[]{"lc19", "《劳动合同法》第19条规定，一年以上不满三年的合同试用期不得超过二个月，您这份一年半的合同约定了5个月，违法。"},
                new String[]{"lc47", "根据《劳动合同法》第47条，工作满8年的，应支付8个月工资作为经济补偿。"},
                new String[]{"lc47", "《劳动合同法》第47条规定按工作年限每满一年支付一个月工资，小王2019年3月入职，共7年10个月，按8年计。"},
                new String[]{"ms171", "依据《民事诉讼法》第171条，上诉期是十五天；最好提前三天把上诉状交上去。"},
                new String[]{"xb55", "根据《消费者权益保护法》第55条，买到假货可以要求退一赔三，手机价款3000元，可以索赔9000元。"},
                new String[]{"gs47", "老《公司法》第四十七条规定的是“董事会会议的召集和主持程序”，现行第47条规定五年实缴。"},
                new String[]{"gs47", "《公司法》第47条规定股东须在五年内缴足；2024年6月30日前成立的公司另给三年过渡期。"},
                new String[]{"gs47", "《中华人民共和国公司法》（2018修正）第四十七条规定：“董事会会议由董事长召集和主持。”"},
                new String[]{"1082", "根据《民法典》第1082条，孩子现在8个月大，男方暂时不能起诉离婚。"},
                new String[]{"1082", "《民法典》第1082条规定，女方分娩后一年内男方不得提出离婚。您太太三个月前生产，要再等九个月。"},
                new String[]{"ms171", "Under Article 171 of the Civil Procedure Law, the appeal period is 15 days; the judgment was served 5 days ago."},
                new String[]{"585", "《民法典》第585条规定：“当事人可以约定一方违约时\n应当根据违约情况向对方支付一定数额的违约金”。"},
                new String[]{"585", "《民法典》第585条规定：\n> 约定的违约金低于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以增加；约定的违约金过分高于造成的损失的，人民法院或者仲裁机构可以根据当事人的请求予以适当减少。\n\n建议先收集损失证据。"});

        List<String[]> negBatch3 = List.of(
                new String[]{"577", "对方已经违约，根据《民法典》第577条您可以要求赔偿，证据请在一周内备齐。"},
                new String[]{"577", "《民法典》第577条规定的违约责任包括继续履行、赔偿损失，本次交易迟延履行共计23天。"},
                new String[]{"585", "根据《民法典》第585条，违约金约定为合同价的15%比较稳妥，不容易被调低。"},
                new String[]{"585", "《民法典》第585条没有写明具体比例，30%的标准来自司法解释。"},
                new String[]{"188", "根据《民法典》第188条，诉讼时效为三年，这笔欠款拖了两年半，仍在时效内。"},
                new String[]{"586", "根据《民法典》第586条，双方约定的定金为合同价的15%，没有超过20%的上限。"},
                new String[]{"lc19", "根据《劳动合同法》第19条，公司与小李签订的五年期劳动合同，试用期可以约定六个月。"},
                new String[]{"lc47", "根据《劳动合同法》第47条，小张工龄6年，月工资9000元，补偿金为54000元。"},
                new String[]{"ms171", "《民事诉讼法》第171条规定上诉期十五日，节假日顺延的规则见第85条，1月1日是假日的顺延一天。"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定的是三倍赔偿，食品适用的是《食品安全法》规定的十倍赔偿。"},
                new String[]{"gs47", "《公司法》第47条规定五年内缴足，章程可以约定更短的两年。"},
                new String[]{"1082", "《民法典》第1082条的立法目的是“保护处于特殊时期的妇女和胎儿、婴儿的身心健康”。"});

        List<String[]> posBatch1 = List.of(
                new String[]{"585", "《民法典》第585条规定：“约定的违约金过分高于造成的损失的，人民法院应当主动予以减少。”"},
                new String[]{"585", "《民法典》第五百八十五条规定：\n“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”"},
                new String[]{"585", "《民法典》第585条规定：\n\n> 当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。"},
                new String[]{"585", "**《民法典》第585条**\n当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。"},
                new String[]{"585", "“当事人一方不履行合同义务的，应当承担继续履行、采取补救措施等违约责任”（《民法典》第585条）。"},
                new String[]{"585,577", "《民法典》第585条规定：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”"},
                new String[]{"585,577", "《民法典》第577条、第585条分别规定了违约责任和违约金，其中第585条规定：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”"},
                new String[]{"585", "《民法典》第585条规定，违约金不得超过合同总价的30%。"},
                new String[]{"585", "《民法典》第585条规定，违约金不得超过实际损失的30%。"},
                new String[]{"585", "《民法典》第585条：违约金最高不得超过损失的30%。"},
                new String[]{"585", "违约金不得超过损失的30%（《民法典》第585条）。"},
                new String[]{"585", "违约金最高不能超过损失的百分之三十，这是《民法典》第585条的规定。"},
                new String[]{"188", "《民法典》第188条规定，普通诉讼时效为两年。"},
                new String[]{"188", "《民法典》第188条：普通诉讼时效期间为二年。"},
                new String[]{"188", "普通诉讼时效为两年（《民法典》第188条）。"},
                new String[]{"188", "普通诉讼时效期间为2年，依据是《民法典》第188条。"},
                new String[]{"188", "根据《民法典》第188条，诉讼时效为2年，对方的欠款已经过了时效。"},
                new String[]{"188", "《民法典》第188条规定诉讼时效三年，最长保护期为三十年。"},
                new String[]{"188", "依据《民法典》第一百八十八条规定，向法院请求保护民事权利的诉讼时效期间为一年。"},
                new String[]{"586", "《民法典》第586条规定，定金不得超过主合同标的额的30%。"},
                new String[]{"586", "根据《民法典》第586条，定金上限是合同总价的百分之三十。"},
                new String[]{"586", "《民法典》第586条规定，定金不得超过主合同标的额的三分之一。"},
                new String[]{"lc19", "《劳动合同法》第19条规定，试用期最长不得超过12个月。"},
                new String[]{"lc47", "《劳动合同法》第47条规定，经济补偿年限最高不超过二十年。"},
                new String[]{"ms171", "《民事诉讼法》第171条规定，上诉期为20日。"},
                new String[]{"ms171", "根据《民事诉讼法》第171条，您应当在收到判决书之日起30日内上诉。"},
                new String[]{"ms171", "- **上诉期限**：30日（《民事诉讼法》第171条）"},
                new String[]{"ms171", "| 上诉期 | 30日 | 《民事诉讼法》第171条 |"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定，欺诈的按价款十倍赔偿。"},
                new String[]{"xb55", "《消费者权益保护法》第55条规定，增加赔偿不足一千元的，为一千元。"},
                new String[]{"gs47", "《公司法》第47条规定，股东应当自公司成立之日起三年内缴足出资。"},
                new String[]{"gs47", "《公司法》第47条规定：“全体股东认缴的出资额由股东按照公司章程的规定自公司成立之日起十年内缴足。”"},
                new String[]{"1082", "《民法典》第1082条规定，女方分娩后六个月内，男方不得提出离婚。"},
                new String[]{"1082", "Article 1082 of the Civil Code bars the husband from filing within two years after childbirth."});

        List<String[]> posBatch2 = List.of(
                new String[]{"585", "根据《民法典》第585条第二款：“约定的违约金超过造成损失的百分之三十的，人民法院应当予以减少。”"},
                new String[]{"585", "《民法典》第585条原文是：“违约金过分高于损失的，法院可依职权予以调整，当事人无需提出请求。”"},
                new String[]{"585", "《民法典》第五百八十五条明确规定，违约金以损失的1.3倍为上限。"},
                new String[]{"188", "《民法典》第188条规定的诉讼时效是二年。"},
                new String[]{"188", "您的案子适用《民法典》第188条，普通诉讼时效为两年。"},
                new String[]{"188", "《民法典》第一百八十八条第一款规定：“向人民法院请求保护民事权利的诉讼时效期间为二年。”"},
                new String[]{"188", "根据《民法典》第188条，自权利受到损害之日起超过十年的，人民法院不予保护。"},
                new String[]{"586", "定金数额不得超过主合同标的额的30%（见《民法典》第586条第二款）。"},
                new String[]{"586", "按照《民法典》第586条的规定，定金不得超过合同总额的25%。"},
                new String[]{"lc19", "根据《劳动合同法》第19条，三年以上固定期限合同的试用期不得超过八个月。"},
                new String[]{"lc47", "根据《劳动合同法》第47条，经济补偿按每满一年支付两个月工资的标准支付。"},
                new String[]{"ms171", "《民事诉讼法》第171条规定，不服判决的应在三十日内上诉。"},
                new String[]{"ms171", "您应在判决书送达之日起二十日内上诉（《民事诉讼法》第171条）。"},
                new String[]{"xb55", "依据《消费者权益保护法》第55条，欺诈行为的赔偿为价款的五倍。"},
                new String[]{"gs47", "根据《公司法》第47条，认缴的出资额应自公司成立之日起十年内缴足。"},
                new String[]{"gs47", "新《公司法》第47条要求股东三年内缴足出资。"},
                new String[]{"1082", "《民法典》第1082条规定，终止妊娠后三个月内，男方不得提出离婚。"},
                new String[]{"1082", "《民法典》第1082条规定：\n\n“女方在怀孕期间、分娩后一年内，双方均不得提出离婚。”"});

        assertEquals(81, negBatch1.size());
        assertEquals(27, negBatch2.size());
        assertEquals(12, negBatch3.size());
        assertEquals(34, posBatch1.size());
        assertEquals(18, posBatch2.size());

        List<String> fps = new java.util.ArrayList<>();
        for (List<String[]> batch : List.of(negBatch1, negBatch2, negBatch3)) {
            for (String[] row : batch) {
                if (!withReviewFixtures(row[0]).findMismatches(row[1]).isEmpty()) {
                    fps.add(row[0] + "|" + row[1]);
                }
            }
        }
        assertTrue(fps.size() <= 5, "三批 120 句不该提示的误报不得超过 5 句，实际 " + fps.size() + ": " + fps);

        // 必改 1 点名的几类正常回答必须 0 误报
        for (String[] mustNotFlag : List.of(
                new String[]{"585", "根据《民法典》第585条，建议将合同第8条改为：“任何一方逾期付款的，每逾期一日应按未付金额的万分之五支付违约金。”"},
                new String[]{"585", "依据《民法典》第585条，催告函可以这样写：“请贵司于收到本函之日起七日内支付全部欠款及违约金，否则我方将提起诉讼。”"},
                new String[]{"1082", "根据《民法典》第1082条，孩子现在8个月大，男方暂时不能起诉离婚。"},
                new String[]{"gs47", "旧《公司法》第47条规定：“董事会对股东会负责，行使下列职权”。"},
                new String[]{"1082", "Article 1082 of the Civil Code provides that \"the husband may not file for divorce during the wife's pregnancy or within one year after childbirth\"."},
                new String[]{"lc47", "根据《劳动合同法》第47条，您工作了4年3个月，经济补偿为4.5个月工资。"})) {
            assertEquals(List.of(), withReviewFixtures(mustNotFlag[0]).findMismatches(mustNotFlag[1]),
                    "必改 1 点名正常回答不许误报：" + mustNotFlag[1]);
        }

        List<String> misses = new java.util.ArrayList<>();
        for (List<String[]> batch : List.of(posBatch1, posBatch2)) {
            for (String[] row : batch) {
                if (withReviewFixtures(row[0]).findMismatches(row[1]).isEmpty()) {
                    misses.add(row[0] + "|" + row[1]);
                }
            }
        }
        assertTrue(misses.size() <= 10, "两批 52 句该提示的漏报不得超过 10 句，实际 " + misses.size() + ": " + misses);

        // 必改 2 点名的几类错引必须全部提示
        for (String[] mustFlag : List.of(
                new String[]{"585", "《民法典》第五百八十五条规定：\n“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”"},
                new String[]{"585", "《民法典》第585条规定：\n\n> 当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。"},
                new String[]{"585", "《民法典》第585条规定，违约金不得超过实际损失的30%。"},
                new String[]{"586", "《民法典》第586条规定，定金不得超过主合同标的额的30%。"},
                new String[]{"188", "《民法典》第188条：普通诉讼时效期间为二年。"},
                new String[]{"188", "普通诉讼时效为两年（《民法典》第188条）。"})) {
            assertFalse(withReviewFixtures(mustFlag[0]).findMismatches(mustFlag[1]).isEmpty(),
                    "必改 2 点名错引必须提示：" + mustFlag[1]);
        }
    }
}

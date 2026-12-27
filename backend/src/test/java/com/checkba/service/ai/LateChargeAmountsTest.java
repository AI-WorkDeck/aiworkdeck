// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#2810：哪些金额会在提醒里被点名。独立复核（19cb373de）的探针原样收在这里；那时的预期是「真实金额不得被换」，
 * 现在模型写的字一个不改，预期改成「文件里有的不得被点名」；「自己算的必须被换」改成「必须被点名」。
 */
class LateChargeAmountsTest {

    private final List<String> wrong = new ArrayList<>();

    /** 文件里写着 file，结果里写 out：这个提醒会点出哪些金额；文件里数太多、没法全记下时什么都不说。 */
    private static List<String> named(String file, String out) {
        var numbers = new TreeSet<BigDecimal>();
        return !LateChargeAmounts.collect(file, numbers) ? List.of()
                : LateChargeAmounts.named(LateChargeAmounts.find(out).stream().filter(a -> !LateChargeAmounts.known(a, numbers)));
    }

    private void p(String file, String out) {
        if (!named(file, out).isEmpty()) wrong.add(file + " / " + out + " -> " + named(file, out));
    }

    private void f(String text) {
        if (!LateChargeAmounts.find(text).isEmpty()) wrong.add(text + " -> " + LateChargeAmounts.find(text));
    }

    @Test
    @DisplayName("复核探针：文件里有这个金额、只是写法不同（大写、混合单位、角分、外币、表头单位、概数、拆开的数字），不点名")
    void amountsWrittenDifferentlyInTheFileAreNotNamed() {
        // 写法（文件里确有该金额）
        String R="违约金30,000元";
        for(String s:List.of("违约金30,000元","违约金3万元","违约金 3 万","违约金叁万元整","违约金30000.00","RMB 30,000 penalty","违约金人民币叁万元整","penalty of RMB 30k","penalty 30K","违约金叁万","违约金为三万","违约金三万块","违约金为３万元","违约金30 000元","违约金30.000,00","违约金30, 000元","违约金30,0\n00元","违约金300\n00元","违约金3 0 , 0 0 0 元","违约金30’000","违约金30´000","违约金30，000元","违约金3.00万","罚金30仟元","违约金30千元","违约金叁萬圓整","违约金叁万零仟零佰元","违约金 叁 万 元","违约金叁万人民币","30,000.-","3*10^4元","penalty: RMB thirty thousand","RMB Thirty Thousand Only","Renminbi thirty thousand yuan","penalty of thirty thousand US dollars","penalty of thirty thousand (30,000)"))p(s,R);
        // 混合写法与角分
        p("违约金3万5千元","违约金35,000元"); p("违约金3万5千元","违约金3万5千元"); p("违约金35,000元","违约金3万5千元"); p("违约金3万5","违约金3.5万元");
        p("违约金1亿2000万元","违约金1.2亿元"); p("违约金1亿2000万元","违约金1亿2000万元"); p("违约金2万零500元","违约金20,500元");
        p("违约金叁仟柒佰伍拾元伍角","违约金3,750.50元"); p("违约金叁仟柒佰伍拾元伍角整","违约金3,750.5元"); p("利息3750元5角","利息3,750.50元"); p("利息叁仟柒佰伍拾元伍角整","利息3,750元");
        p("违约金一万五千","违约金15,000元"); p("违约金一万五","违约金15,000元");
        // 外币
        p("违约金叁万美元","违约金30,000美元"); p("违约金为三万美元整","违约金3万美元"); p("违约金叁万港币","违约金HK$30,000"); p("违约金伍万欧元","违约金€50,000"); p("违约金伍万美元整","违约金US$50,000"); p("违约金美元叁万","违约金$30,000");
        p("liquidated damages of USD 2.5m","liquidated damages of $2.5 million"); p("penalty of USD 5k","penalty of $5,000"); p("penalty of US Dollars Five Thousand","penalty of $5,000"); p("a penalty of five thousand Singapore dollars","a penalty of S$5,000"); p("interest of one thousand five hundred dollars","interest of $1,500"); p("interest of ninety dollars per day","interest of $90 per day"); p("interest of twelve hundred and fifty dollars","interest of $1,250");p("penalty of 2.5 mn","penalty of $2.5 million"); p("penalty of $2.5MM","penalty of $2.5 million");p("penalty of 1,500 thousand","penalty of $1.5 million");
        // 表头单位
        for(String h:List.of("（单位：万元）","单位：人民币万元","单位：万","金额（万）","单位：万美元","单位：美元万元","(RMB'000)","(RMB’000)","(RMB thousand)","(in RMB thousands)","in thousands of RMB","(USD thousands)","(RMB million)","(in millions)","千港元","人民币千元","（万圆）")) p(h+"\n违约金 3 30",h.contains("illion")?"违约金3,000,000元":h.contains("千")||h.contains("000")||h.contains("housand")?"违约金30,000元":"违约金30,000元");
        // 四舍五入/概数
        p("利息2,265.37元","利息2,265元"); p("利息32,560元","利息3.3万元"); p("利息32,560元","利息约3.3万元"); p("利息32,560元","利息3万余元"); p("利息2,265元","利息2,000余元"); p("利息2,265元","利息约2,300元"); p("利息2,265元","利息超过2,000元"); p("利息2,265元","利息近2,300元"); p("interest 2,265","interest of about $2,300"); p("interest 2,265","interest of around $2,300"); p("interest 2,265","interest of roughly $2,300"); p("利息2,265元","利息大约2,300元"); p("利息2,265元","利息2,300元左右"); p("违约金 235,650元","违约金 23.6万元"); p("违约金235,000元","违约金24万元");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    @DisplayName("复核探针：欠款、总价、已付、基数、比率、天数、期数，写在违约金旁边也不点名")
    void otherMoneyRatesAndDaysAreNotNamed() {
        // 本金/基数/别的钱（数字不在文件里，例如由总价减已付得出 344,000）
        for(String s:List.of("违约金按日万分之五计，欠付租金 90,000 元。","利息以 500,000 元为基数。","利息基数 344,000 元","违约金计算基数：344,000元，每日万分之三。","逾期付款应按日万分之三支付违约金，现尚欠 344,000 元。","发包人应支付违约金，剩余 344,000 元未付。","逾期付款违约金：每日万分之三；未付余额 344,000 元。","逾期付款违约金：每日万分之三，余额 344,000 元。","逾期付款违约金为每日万分之三，截至目前尾款344,000元未付。","违约金为每日万分之三，已付 516,000 元，还有 344,000 元没有付。","逾期利息自次日起算，应付而未付的 344,000 元","违约金约定为日万分之三，工程总价860,000元，已付516,000元，剩余344,000元。","违约金最高不超过合同总额 1,200,000 元的 20%","违约金以总价 860,000 元的 5% 为限","利息、本金合计 344,000 元","违约金条款见第8条；合计未付 344,000 元","应付本息合计 206,000 元","Interest accrues daily; the balance of $344,000 remains due.","Late charges apply at 0.03% per day, and $344,000 is still owed.","interest on $344,000","late fee applies to the remaining balance of $344,000","If the $344,000 is not paid, a late charge of 0.03% per day applies.","逾期付款违约金（每日万分之三）按未付的344,000元计","利息从344,000元起算","违约金：以344,000元为计算基数","违约金：344,000元×0.03%×10天","违约金=344,000元*0.03%*10","违约金 = 344,000 × 0.0003 × 10","违约金：按344,000元 × 0.03%","按344,000元的万分之三计算违约金","违约金按344,000元的万分之三计算","违约金按 344,000 元、每日万分之三计算","违约金，工期延误的另扣 2,000 元","诉请：返还货款及违约金，诉讼标的额 1,344,000 元"))f(s);
        // 比率/天数/条款号
        for(String s:List.of("违约金年化约109.5%，逾期81天","利息月息2分","违约金相当于每万元每日5元","利息折合每100元每天0.05元","违约金约为LPR的4倍","违约金共涉及3万平方米","违约金 = 81 天","违约金≈109.5","违约金=109.5%/年","违约金 = 第4.1条","违约金：10月≈81日","利息=0.0005","违约金=3期","违约金 = 2026-12-25","违约金约≈3笔","违约金＝3 个月","违约金：1.5倍","违约金=30次","利息= 12 期","interest = 81 calendar days","interest = 12 instalments","late fee = 0.05 percent","利息：年利率=3.45（LPR）","违约金日费率=0.05","逾期利率 = 1.5 倍"))f(s);
        // 表格
        f("| 项目 | 违约金标准 | 未付 |\n|---|---|---|\n| 工程款 | 万分之三 | 344,000 |");
        f("| 事项 | 内容 |\n|---|---|\n| 逾期付款违约金 | 每日万分之三，剩余 344,000 元 |\n| 已付 | 516,000 元 |\n| 合计 | 344,000 元 |");
        f("| 违约金约定 | 合同总价 | 已付 | 剩余 |\n|---|---|---|---|\n| 每日万分之三 | 860,000元 | 516,000元 | 344,000元 |");
        f("| 逾期付款违约金 | 合同总价 | 已付 | 剩余 |\n|---|---|---|---|\n| 逾期付款违约金 | 860,000元 | 516,000元 | 344,000元 |");
        f("## 违约金\n\n| 项目 | 金额 |\n|---|---|\n| 剩余 | 344,000 |");
        f("| 期数 | 逾期利息天数 | 违约金日率 |\n|---|---|---|\n| 1 | 81 | 0.05 |");
        f("| 期数 | 违约金计算天数 | 违约金率 | 违约金倍数 |\n|---|---|---|---|\n| 1 | 81 | 0.05 | 1.5 |");
        f("| Period | Interest % | Interest period |\n|---|---|---|\n| 1 | 0.05 | 12 |");
        f("| 序号 | 违约金依据 | 违约金期数 |\n|---|---|---|\n| 1 | 4.1 | 3 |");
        f("## 逾期付款与违约金\n\n已付 516,000 元，剩余 344,000 元。\n- 违约金为每日万分之三。");
        f("### 违约金\n- 总价 860,000 元，已付 516,000 元，剩 344,000 元。");
        f("逾期付款违约金的约定：\n- 第三期进度款 344,000 元应于 9 月 1 日支付；\n- 逾期每日万分之三。");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    @DisplayName("复核场景：装修款余额、修订中的数字、借条、大写美元、30k、角分、千元表都不点名；算出来的点名")
    void reviewScenes() {
        String contract = "合同总价 860,000 元。逾期付款的，按未付金额每日万分之三支付违约金。工期每延误一天扣 2,000 元。\n516000";
        p(contract, "发包人应按日万分之三支付违约金，现已付 516,000 元，尚欠 344,000 元。");
        p(contract, "| 事项 | 情况 |\n|---|---|\n| 逾期付款违约金 | 每日万分之三，尚欠 344,000 元 |");
        p(contract, "## 三、逾期付款与违约金\n截至今天已付 516,000 元，剩余 344,000 元。\n合同约定每日万分之三。");
        p("乙方逾期交付的，应支付违约金人民币3⟦原:2⟧0,000元。", "合同约定违约金为 30,000 元。");
        p("违约金3⟦增:0⟧,000元", "违约金 30,000 元");
        p("逾期不还，另付违约金3万5千元。", "借条写明逾期违约金 35,000 元。");
        p("违约金为伍万美元整。", "违约金为 US$50,000（第 8 条）。");
        p("The parties agree on a late charge of RMB 30k.", "The late charge is RMB 30,000 (clause 8).");
        p("被告给付原告利息叁仟柒佰伍拾元伍角。", "判决确定利息 3,750.50 元。");
        p("(RMB thousand)\n1250", "Accrued interest is RMB 1,250,000.");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
        assertEquals(List.of("2,265 元"), named(contract, "违约金合计 2,265 元。"));
    }

    @Test
    @DisplayName("自己算的必须点名：证据里的十倍错数与各种错法，照原文写法")
    void amountsTheAiWorkedOutAreNamed() {
        String lease = "月租金人民币3万元，乙方应于每月5日前支付当月租金。每逾期一日，按欠付金额的万分之五支付违约金。\n| 2026年10月 | 30,000 | 0 | 30,000 |\n| 合计 | 120,000 | 30,000 | 90,000 |";
        assertEquals(List.of("12,150元", "7,500元", "3,000元", "22,650元"), named(lease, "| 月份 | 欠付金额 | 逾期天数 | 违约金（万分之五/日） |\n|---|---|---|---|\n"
                + "| 10月 | 30,000 | 81天 | 12,150元 |\n| 11月 | 30,000 | 50天 | 7,500元 |\n| 12月 | 30,000 | 20天 | 3,000元 |\n| 合计 | | | 22,650元 |"));
        assertEquals(List.of("5,580元"), named("剩余货款186万元", "按未付金额186万元计算，每日违约金为5,580元。法院可能调减。"));
        assertEquals(List.of("2,265元", "1,215元", "750元", "300元"), named(lease, "逾期违约金截至今天约2,265元（10月1,215元 + 11月750元 + 12月300元）"));
        assertEquals(List.of("7,065元"), named(lease, "**违约金**：按合同第4.1条每日万分之五计算，截至发函日暂计7,065元（10月逾期81天×30,000×0.05%）。"));
        assertEquals(List.of("2,265 元"), named(lease, "违约金：按合同（日万分之五），截至 12 月 25 日暂计 **2,265 元**，实际计至付清之日。"));
        assertEquals(List.of("RMB 2,265"), named(lease, "Late charges to date: RMB 2,265 on unpaid rent of RMB 90,000."));
        assertEquals(List.of("$1,215.50"), named(lease, "$1,215.50 in accrued interest"));
        assertEquals(List.of("2,265元"), named(lease, "暫計違約金2,265元，請核對。"));
        assertEquals(List.of("3,290"), named("", "| 日期 | 事项 | 金额（元） |\n|---|---|---|\n| 3月 | 借款 | 80,000 |\n| 至今 | 逾期利息 | 3,290 |"));
        assertEquals(List.of("412 元"), named("", "违约金按日万分之三计，目前约 412 元。"));
        assertEquals(List.of("1,460 元"), named("", "解约违约金为余额的 20%，即 1,460 元。余额 7,300 元。"));
        assertEquals(List.of("22,650", "7,500"), named(lease, "| Month | Late charge |\n|---|---|\n| October | 22,650 |\n| November | 7,500 |"));
    }

    @Test
    @DisplayName("自拟的 78 条措辞：该点的点出原文写着的金额且只点它，该安静的一个不点")
    void ownPhrases() throws Exception {
        String all = new String(getClass().getResourceAsStream("/late-charge-phrases.txt").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int count = 0;
        for (String block : all.split("(?m)^@@ ")) {
            if (block.startsWith("#")) continue;
            count++;
            String head = block.substring(0, block.indexOf('\n')), rest = block.substring(block.indexOf('\n') + 1), want = head.split("\\|")[1];
            int cut = rest.indexOf("\n--\n");
            List<String> got = named(rest.substring(cut + 4), rest.substring(0, cut));
            boolean right = want.equals("-") ? got.isEmpty() : got.size() == want.split(";").length && java.util.Arrays.stream(want.split(";")).allMatch(w -> got.stream().anyMatch(g -> squeezed(g).contains(squeezed(w))));
            if (!right) wrong.add(head + " -> " + got);
        }
        assertEquals(78, count);
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    private static String squeezed(String s) {
        return s.replace(",", "").replace(" ", "");
    }

    @Test
    @DisplayName("空格隔开的千分位：点出原文整个金额，绝不点其中一截")
    void spacedThousandsAreOneAmount() {
        for (String amount : List.of("22 650 元", "22\u00A0650元", "1 222 650元", "22 650.50元"))
            assertEquals(List.of(amount), named("", "违约金约 " + amount + "。"));
        assertTrue(named("违约金22,650元", "违约金约 22 650 元。").isEmpty());
        assertEquals(List.of("$22 650"), named("", "Late charges come to $22 650."));
    }

    @Test
    @DisplayName("一个认不准的数只跳过它自己；科学记数照数值收；全角与大写照原文点名")
    void oneOddNumberDoesNotSilenceTheRest() {
        assertEquals(List.of("2,265元"), named("面积 3×10^2 平方米，编号 1e999，系数 2*10^-3。", "违约金2,265元"));
        assertTrue(named("违约金 3×10^2 元", "违约金300元").isEmpty());
        assertEquals(List.of("２２，６５０元"), named("", "违约金为２２，６５０元。"));
        assertEquals(List.of("人民币贰万贰仟陆佰伍拾元"), named("", "违约金为人民币贰万贰仟陆佰伍拾元整。"));
    }

    @Test
    @DisplayName("科学记数写的金额：整笔点出或不说，绝不点其中一截；文件里有同一个数就不点")
    void scientificAmountsAreNamedWhole() {
        for (String amount : List.of("人民币3.5e+4", "3.5e+4元", "3.5E4元", "1.2×10^4元", "1.2 x 10^4 元", "$1.2*10^4", "人民币1.2×10^4"))
            assertEquals(List.of(amount), named("本金41元", "违约金为" + amount + "。"));
        assertTrue(named("利息35,000元", "利息为人民币3.5e+4。").isEmpty());
        assertTrue(named("利息12000元", "违约金为1.2×10^4元。").isEmpty());
        assertEquals(List.of("1.2×10^4元"), named("利息15,000元", "违约金为1.2×10^4元。"));
        for (String odd : List.of("1.2×10^4万元", "3.5e+4万元", "人民币3.5e+4万", "3.5e+123元", "1.2×10^123元", "10^4元", "1.2×10**4元", "1.2×10^−4元"))
            assertEquals(List.of(), named("", "违约金为" + odd + "。"), odd);
        assertEquals(List.of("900元"), named("", "违约金 = 90,000 × 10^-4 × 100 = 900元"));
        assertEquals(List.of("4,500"), named("", "违约金 = 90,000 × 5×10^-4 × 100 = 4,500"));
        assertEquals(List.of("9,000"), named("", "违约金 = 90,000 × 10^-1 = 9,000"));
    }

    @Test
    @DisplayName("大写或小写的角分：连角分整笔点出，与文件里的数比的也是整笔；「三角债」「一分不少」不是角分")
    void amountsWithJiaoAndFenAreNamedWhole() {
        for (String amount : List.of("人民币壹佰贰拾叁元肆角伍分", "壹佰贰拾叁元零伍分", "123元4角5分", "123元零5分", "123元5分"))
            assertEquals(List.of(amount), named("本金123元", "利息为" + amount + "。"));
        for (String file : List.of("利息123.45元", "利息壹佰贰拾叁元肆角伍分", "利息123元4角5分"))
            assertTrue(named(file, "利息为人民币壹佰贰拾叁元肆角伍分。").isEmpty(), file);
        for (String file : List.of("利息123.05元", "利息壹佰贰拾叁元零伍分整", "利息123元零5分"))
            assertTrue(named(file, "利息为123元5分。").isEmpty(), file);
        for (String said : List.of("违约金3,000元一分不少", "违约金3,000元三角债", "违约金3,000元5分之一"))
            assertTrue(named("违约金3,000元", said).isEmpty(), said);
    }

    @Test
    @DisplayName("点出的金额：不含「约」、不加币种，同一个数一次，最多四个（第四个只表示还有），太长的只留数字与单位")
    void amountsAreNamedAsWritten() {
        assertEquals(List.of("22,650元"), named("", "违约金约22,650元，即违约金 22,650 元"));
        assertEquals(List.of("2.3万元", "¥45"), named("", "违约金2.3万元、违约金¥45"));
        assertEquals(List.of("123,456,789,012.12元"), named("", "违约金人民币 123,456,789,012.12元"));
        assertEquals(4, named("", "违约金1元、2元、3元、4元、5元").size());
    }

    @Test
    @DisplayName("修订建议：新文字与理由都看；「违约金」三个字留在原文里也认得；比率、天数、删除不算")
    void amountsInATrackedChangeAreFound() {
        assertEquals(1, LateChargeAmounts.inEdit("每日支付违约金", "每日支付违约金5,580元", null).size());
        assertEquals(1, LateChargeAmounts.inEdit("每日按千分之三支付违约金", "每日支付5,580元", "写明具体数额").size());
        assertEquals(1, LateChargeAmounts.inEdit("5,000", "5,580", "违约金按未付金额重新计算").size(), "only the number was changed");
        assertEquals(1, LateChargeAmounts.inEdit("甲方", "乙方", "按此计算每日违约金为5,580元").size());
        for (String[] e : new String[][] {{"违约金为千分之三", "违约金为万分之五", "日息过高"}, {"支付违约金", "", "删除"}, {"违约金自第15日起算", "30", "天数"},
                {"违约金", "欠付租金77,000元及违约金", "补全"}, {"总价", "总价5,580元", "更正"}, {null, null, null}})
            assertTrue(LateChargeAmounts.inEdit(e[0], e[1], e[2]).isEmpty(), java.util.Arrays.toString(e));
    }

    private static String capital(long n, boolean full) {
        String digits = "零壹贰叁肆伍陆柒捌玖", t = "" + n;
        String[] units = {"", "拾", "佰", "仟", "万", "拾", "佰", "仟"};
        StringBuilder b = new StringBuilder();
        boolean zero = false;
        for (int i = 0; i < t.length(); i++) {
            int d = t.charAt(i) - '0', p = t.length() - 1 - i;
            if (full) b.append(digits.charAt(d)).append(units[p]);
            else if (d == 0) {
                zero = true;
                if (p == 4) b.append("万");
            } else {
                if (zero) b.append("零");
                zero = false;
                b.append(digits.charAt(d)).append(units[p]);
            }
        }
        return b + "元整";
    }

    @Test
    @DisplayName("复核随机测试：两种大写金额都读得对；乱字不抛异常；很长的输入不会卡住")
    void randomAndLongInputs() {
        Random random = new Random(7);
        for (int i = 0; i < 4_000; i++) {
            long n = 1 + random.nextInt(99_999_999);
            if (i % 2 == 0) n = Math.max(1000, n / 1000 * 1000);
            for (boolean full : new boolean[] {false, true}) {
                var numbers = new TreeSet<BigDecimal>();
                LateChargeAmounts.collect("违约金" + capital(n, full), numbers);
                assertTrue(numbers.contains(new BigDecimal(n)), capital(n, full) + " " + n + " " + numbers);
            }
        }
        String alphabet = "0123456789０９,，.． \u00A0\n元万亿千仟百拾零壹贰违约金利息约=≈¥$RMB|*-：。;；%天k'000 thousand million dollars⟦原:⟧角分eE+";
        for (int i = 0; i < 50_000; i++) {
            StringBuilder b = new StringBuilder();
            for (int k = random.nextInt(40); k >= 0; k--) b.append(alphabet.charAt(random.nextInt(alphabet.length())));
            LateChargeAmounts.collect(b.toString(), new TreeSet<>());
            LateChargeAmounts.find(b.toString());
        }
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(60), () -> {
            for (String filler : List.of(" ", "9", "9,", "9 ", "违约金", "万", "1万", "一", "一 ", "十", "(", "|", "欠付", "利息5", "a ", "*", "one ", "1\n", "'", "⟦")) {
                String text = "违约金" + filler.repeat(190_000 / filler.length()) + "元";
                LateChargeAmounts.find(text);
                LateChargeAmounts.collect(text, new TreeSet<>());
            }
        });
        assertTrue(LateChargeAmounts.find("违约金5元".repeat(50_000)).isEmpty(), "over the limit: not looked at");
    }
}

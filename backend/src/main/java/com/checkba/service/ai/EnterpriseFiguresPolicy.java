// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.Arithmetic;
import com.checkba.service.ai.tools.EquityPenetration;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 企业数据问答与数字结论的收口（dev-board#1922）。一轮运行一个实例，编排器在分发层与收尾点调用。
 * <ul>
 *   <li><b>路由</b>：企业信息类问题、企查查工具本轮已下发、还没用过任何企查查工具时，第一次
 *       {@code search_web} / {@code browse_url} 不执行，回一句「先用企查查」。只拦一次：企查查查不到的
 *       （新闻、估值）之后照样能上网查。</li>
 *   <li><b>算式复核</b>：最终回答里「算式 = 结果」由代码重算（{@link Arithmetic#findMismatches}），
 *       不一致就隐形提醒一轮；更正后仍不一致，收尾时把代码复算结果如实附在回答末尾。</li>
 *   <li><b>否定结论</b>：股权类问题回答了「0% / 未持有」，而本轮没有一次覆盖完整的穿透，也没说明覆盖范围，
 *       提醒一轮：要么跑 {@code qichacha_equity_penetration}，要么改成「无法确定」并写明已查范围。</li>
 * </ul>
 * 提醒每轮最多一次，不会循环。实录：qwen3.8-max 先 search_web、只查控股股东一支就断言 0%、两处乘法各错 10 倍。
 *
 * <p><b>0.98.0 起算式复核关闭</b>（{@link #ARITHMETIC_RECHECK_ENABLED}，dev-board#2625）：复核把连等式
 * {@code A × b × c = A × b' × c = R} 拆错，把正确的金额判成算错，隐形提醒让模型把对的 12,000「更正」成 24,000，
 * 末尾还附错误的「系统复算」。关闭后算式既不提醒也不附说明；否定结论那条提醒不受影响。修好的复核见 PR #2536（0.98.1）。
 */
final class EnterpriseFiguresPolicy {

    /**
     * 算式复核总开关：false 时 {@link #finalAnswerReminder} 不因算式提醒、{@link #finalNotice} 永不附「系统复算」。
     * 把对的金额「更正」错和算错一样严重，复核修到不再误报之前保持关闭（dev-board#2625）。
     */
    static final boolean ARITHMETIC_RECHECK_ENABLED = false;

    static final String PENETRATION_TOOL = "qichacha_equity_penetration";
    private static final Set<String> COMPANY_TOOLS = Set.of("qichacha_query", PENETRATION_TOOL, "tushare_query");

    /** 问的是持股比例 / 穿透。 */
    private static final Pattern EQUITY_QUESTION = Pattern.compile(
            "穿透|间接持有|间接持股|持股比例|股权比例|持有.{0,12}(?:股权|股份)|股比|实际控制人|受益所有人"
                    + "|(?i)equity\\s+penetration|indirect(?:ly)?\\s+(?:hold|own)|shareholding|ownership\\s+(?:stake|percentage)"
                    + "|beneficial\\s+owner");

    /** 否定结论：持股为 0 / 未持有。 */
    private static final Pattern NEGATIVE = Pattern.compile(
            "(?:未|没有|并未|并不|不)(?:直接或间接|直接|间接)?(?:持有|持股)"
                    + "|(?:持股|持有|股权|股份|比例)[^。；;\\n]{0,12}?(?:为|是|=|：|:)\\s*(?:0(?:\\.0+)?\\s*[%％]|零|0(?![.\\d]))"
                    + "|无(?:任何)?(?:直接|间接)?持股"
                    + "|(?i)(?:does\\s+not|doesn't|did\\s+not)\\s+(?:directly\\s+or\\s+indirectly\\s+|indirectly\\s+)?(?:hold|own)"
                    + "|\\b0(?:\\.0+)?\\s*%\\s+(?:stake|shareholding|interest)|\\bno\\s+(?:direct\\s+or\\s+)?(?:indirect\\s+)?(?:stake|shareholding)");

    /** 回答已经交代了覆盖范围 / 不确定性。 */
    private static final Pattern CAVEAT = Pattern.compile(
            "无法确定|不能确定|尚不能|覆盖率|未穿透|未能穿透|未查询|未查到的|不完整|待核实|下限|至少"
                    + "|(?i)cannot\\s+(?:be\\s+)?determine|coverage|incomplete|not\\s+(?:fully\\s+)?traced|at\\s+least|lower\\s+bound");

    private boolean webRedirected;
    private boolean companyToolRan;
    /** 最近一次穿透的覆盖情况：null = 本轮没跑过。 */
    private Boolean penetrationComplete;
    private boolean reminded;
    private boolean noticed;

    static boolean isEquityQuestion(String userMessage) {
        return userMessage != null && EQUITY_QUESTION.matcher(userMessage).find();
    }

    /** 网页查询准入：返回 null 放行；非 null 则不执行，把文本当工具结果回给模型。 */
    synchronized String admit(String toolName, String userMessage, Set<String> offeredTools) {
        if (webRedirected || companyToolRan || toolName == null || offeredTools == null
                || !LawSourceDownPolicy.WEB_LOOKUP_TOOLS.contains(toolName)) return null;
        boolean penetration = offeredTools.contains(PENETRATION_TOOL);
        if (!offeredTools.contains("qichacha_query") && !penetration) return null;
        if (!ToolDisclosurePolicy.mentionsCategory(userMessage, "enterprise-data")) return null;
        webRedirected = true;
        String first = penetration && isEquityQuestion(userMessage)
                ? "qichacha_equity_penetration（股权穿透：逐层查全部股东、按路径相乘相加并给出覆盖率）"
                : "qichacha_query（企业工商信息：股东、注册资本、法定代表人等）";
        String firstEn = penetration && isEquityQuestion(userMessage)
                ? "qichacha_equity_penetration (walks every shareholder path, multiplies and sums, and reports coverage)"
                : "qichacha_query (registry record: shareholders, registered capital, legal representative)";
        return LangText.of(
                "[系统提示] 这是企业信息类问题，本轮企查查工具可用。请先调用 " + first + "；企查查查不到的信息再用网页补充。"
                        + "本次 " + toolName + " 未执行。",
                "[System notice] This is a company-information question and the company registry tools are available. "
                        + "Call " + firstEn + " first; use the web only for what the registry cannot answer. This "
                        + toolName + " call was not executed.");
    }

    synchronized void noteResult(String toolName, boolean success, String output) {
        if (toolName == null || !COMPANY_TOOLS.contains(toolName)) return;
        companyToolRan = true;
        if (PENETRATION_TOOL.equals(toolName) && success && output != null) {
            if (output.startsWith(EquityPenetration.COMPLETE_MARKER)) penetrationComplete = true;
            else if (output.startsWith(EquityPenetration.INCOMPLETE_MARKER)) penetrationComplete = false;
        }
    }

    /** 收尾核对：有问题返回一次性的隐形提醒，否则 null。 */
    synchronized String finalAnswerReminder(String answer, String userMessage) {
        if (reminded || answer == null || answer.isBlank()) return null;
        List<Arithmetic.Mismatch> wrong = ARITHMETIC_RECHECK_ENABLED ? Arithmetic.findMismatches(answer) : List.of();
        boolean negative = (isEquityQuestion(userMessage) || penetrationComplete != null)
                && !Boolean.TRUE.equals(penetrationComplete)
                && NEGATIVE.matcher(answer).find() && !CAVEAT.matcher(answer).find();
        if (wrong.isEmpty() && !negative) return null;
        reminded = true;
        StringBuilder zh = new StringBuilder("[系统提醒] 以下是给你的内部提醒，不要在回答里复述或提到。收尾核对发现问题，请更正后再结束：\n");
        StringBuilder en = new StringBuilder("[System reminder] This reminder is internal: do not repeat or mention it in the answer. The final-answer check found problems; correct them before finishing:\n");
        if (!wrong.isEmpty()) {
            zh.append("- 算式结果与代码复算不一致：").append(list(wrong, true))
                    .append("。引用了这些数字的地方（合计、估值换算、标题或结论句）要一并改正；需要再算就调用 calculate，不要心算。\n");
            en.append("- Arithmetic does not match the exact recomputation: ").append(list(wrong, false))
                    .append(". Fix every place that reuses these numbers (totals, valuation, headline, conclusion); "
                            + "use the calculate tool for any further arithmetic instead of mental math.\n");
        }
        if (negative) {
            zh.append("- 你给出了「0% / 未持有」的否定结论，但本轮没有一次覆盖完整的股权穿透。若 qichacha_equity_penetration 可用，"
                    + "先调用它查全部股东路径；否则把结论改为「无法确定」，写明已查了哪些股东、哪些没查。\n");
            en.append("- You concluded 0% / no holding, but no complete equity penetration was run this turn. If "
                    + "qichacha_equity_penetration is available, run it over all shareholder paths first; otherwise say the "
                    + "result cannot be determined and list which shareholders were and were not checked.\n");
        }
        zh.append("改完后用「更正：」开头给出更正后的结论，不要重复没有问题的部分。");
        en.append("Then reply with the corrected conclusion, starting with \"Correction:\", without repeating unaffected parts.");
        return LangText.of(zh.toString(), en.toString());
    }

    /** 提醒过一轮后仍有算式不一致：返回附在回答末尾的如实说明，只一次；否则 null。 */
    synchronized String finalNotice(String answer) {
        if (!ARITHMETIC_RECHECK_ENABLED || !reminded || noticed || answer == null) return null;
        List<Arithmetic.Mismatch> wrong = Arithmetic.findMismatches(answer);
        if (wrong.isEmpty()) return null;
        noticed = true;
        return LangText.of("\n\n> 请核对算式：" + list(wrong, true) + "。",
                "\n\n> Please check this arithmetic: " + list(wrong, false) + ".");
    }

    private static String list(List<Arithmetic.Mismatch> wrong, boolean zh) {
        StringBuilder b = new StringBuilder();
        for (Arithmetic.Mismatch m : wrong) {
            if (b.length() > 0) b.append(zh ? "；" : "; ");
            b.append(zh ? "「" + m.expression() + "」写作 " + m.written() + "，应为 " + m.recomputed()
                    : "\"" + m.expression() + "\" written as " + m.written() + ", should be " + m.recomputed());
        }
        return b.toString();
    }
}

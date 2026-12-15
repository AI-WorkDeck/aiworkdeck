// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.lawfirm;

import com.checkba.service.AppLanguageService;
import com.checkba.service.LangText;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 利冲命中的「法规依据」按律所所在法域给出（dev-board#2016）。
 *
 * <p>法域来自收案参数 {@code jurisdiction}（插件或表单传入，如 {@code CN}、{@code US}、{@code US-NY}）：
 * <ul>
 *   <li>CN / PRC：《律师法》与全国律协《律师执业行为规范》（原有口径）；</li>
 *   <li>US / US-XX：ABA Model Rules of Professional Conduct 1.7 / 1.9 / 1.10 / 1.18，带州代码时提示核对该州规则；</li>
 *   <li>其他法域：不引具体条文，只说明适用的利冲规则类别。</li>
 * </ul>
 * 未传时：简体中文界面沿用中国口径（既有律所用户不变），其他界面用中性表述——不能在英文的美国场景里引全国律协。
 *
 * <p>DRAFT：美国条文对应关系待执业律师复核。复核通过前 {@link #US_CITATIONS_APPROVED} 为 false：美国事项
 * 只显示中性表述（带州代码时附州规则提示），不显示 ABA 条文（GM 要求放在草稿开关后，dev-board#2016）。
 */
final class ConflictCitations {

    /** 美国条文（{@link #us}）经 Legal Desk 与所有者审定后改为 true，同时按审定稿更新条文。 */
    static final boolean US_CITATIONS_APPROVED = false;

    enum Rule { R1_DIRECT, R2_RETAINER, Y1_OTHER_MATTER, Y2_FORMER_CLIENT, Y3_AFFILIATE, Y4_INFLIGHT, GRAPH, CLEAR }

    private enum Kind { PRC, US, NEUTRAL }

    private final Kind kind;
    private final String usState;

    private ConflictCitations(Kind kind, String usState) {
        this.kind = kind;
        this.usState = usState;
    }

    static ConflictCitations forJurisdiction(String raw) {
        String j = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replace('_', '-');
        if (j.isEmpty()) {
            return new ConflictCitations(AppLanguageService.ZH_CN.equals(LangText.localeCode()) ? Kind.PRC : Kind.NEUTRAL, null);
        }
        if (j.equals("CN") || j.equals("PRC") || j.startsWith("CN-")) return new ConflictCitations(Kind.PRC, null);
        if (j.equals("US") || j.equals("USA")) return new ConflictCitations(Kind.US, null);
        if (j.matches("US-[A-Z]{2}")) return new ConflictCitations(Kind.US, j.substring(3));
        return new ConflictCitations(Kind.NEUTRAL, null);
    }

    String cite(Rule rule) {
        return switch (kind) {
            case PRC -> prc(rule);
            case US -> (US_CITATIONS_APPROVED ? us(rule) : neutral(rule)) + stateNote();
            case NEUTRAL -> neutral(rule);
        };
    }

    /** 句首的内部规则码：「【G0_CLEAR】」「【RED · R2_RETAINER_ADVERSARY】」「Y1_… - 」。 */
    private static final Pattern RULE_CODE_PREFIX = Pattern.compile("^(?:【(?:[A-Z]+ · )?([A-Z]\\d_[A-Z_]+)】|([A-Z]\\d_[A-Z_]+) - )\\s*");

    /**
     * 去掉句首的内部规则码（dev-board#2260）。新生成的文字不再带码；旧记录落库时带着，读出来给人看之前过一遍。
     * 规则码本身走 ruleCode / primaryRuleCode 字段。
     */
    static String withoutRuleCode(String text) {
        return text == null ? null : RULE_CODE_PREFIX.matcher(text).replaceFirst("");
    }

    /** 句首的规则码；没有时为 null。 */
    static String ruleCodeOf(String text) {
        Matcher m = RULE_CODE_PREFIX.matcher(text == null ? "" : text);
        return m.find() ? (m.group(1) != null ? m.group(1) : m.group(2)) : null;
    }

    /** 无冲突时的摘要。 */
    String clearSummary() {
        String scope = LangText.of("经检索全所在办案件、常年法律顾问、历史客户及关联方库，未发现利益冲突。",
                "no conflict found across the firm's active matters, retainer clients, former clients and related parties.");
        String sep = LangText.of("：", ": ");
        return cite(Rule.CLEAR) + sep + scope;
    }

    private String stateNote() {
        if (usState == null) return "";
        return LangText.of("；另请核对 " + usState + " 州职业行为规则的对应条款",
                "; also check the corresponding " + usState + " rule of professional conduct");
    }

    private static String prc(Rule rule) {
        return switch (rule) {
            case R1_DIRECT -> LangText.of("《中华人民共和国律师法》第三十九条第一款、全国律协《律师执业行为规范》第五十一条第（一）（二）项",
                    "PRC Lawyers Law art. 39(1); ACLA Code of Conduct for Lawyers art. 51(1)-(2)");
            case R2_RETAINER -> LangText.of("全国律协《律师执业行为规范》第五十一条第（四）项：在委托人处于常年法律顾问关系期间，不得代理他人与该委托人之间的诉讼或仲裁",
                    "ACLA Code of Conduct for Lawyers art. 51(4): while a client retains the firm as standing counsel, the firm may not act for others in litigation or arbitration against that client");
            case Y1_OTHER_MATTER -> LangText.of("全国律协《律师执业行为规范》第五十一条第（三）项、第五十二条第（一）项：需征询该客户承办律师放行、取得客户书面豁免并建立信息隔离墙",
                    "ACLA Code of Conduct for Lawyers arts. 51(3) and 52(1): requires clearance by the client's lawyer, the client's written waiver and an information barrier");
            case Y2_FORMER_CLIENT -> LangText.of("全国律协《律师执业行为规范》第五十一条第（五）项、第五十二条第（二）项：对抗历史结案客户，需原承办律师确认不涉及原委托事项中获知的保密信息",
                    "ACLA Code of Conduct for Lawyers arts. 51(5) and 52(2): acting against a former client requires the original lawyer to confirm no confidential information from that matter is involved");
            case Y3_AFFILIATE -> LangText.of("全国律协《律师执业行为规范》第五十条、第五十三条：关联方/控股股东/一致行动人潜在利冲，需关联案件承办律师征询放行",
                    "ACLA Code of Conduct for Lawyers arts. 50 and 53: a potential conflict through an affiliate, controlling shareholder or party acting in concert requires clearance by the related matter's lawyer");
            case Y4_INFLIGHT -> LangText.of("全国律协《律师执业行为规范》第五十条及律所收案排他规范：与在途立项主体存在对抗交叉，需在途案件主办律师协同确认",
                    "ACLA Code of Conduct for Lawyers art. 50 and the firm's intake rules: adverse overlap with a pending intake requires confirmation by its lead lawyer");
            case GRAPH -> LangText.of("全国律协《律师执业行为规范》第五十条、第五十一条第（三）项、第五十三条：对抗本所客户或其关联主体，需客户维护人确认并征询放行",
                    "ACLA Code of Conduct for Lawyers arts. 50, 51(3) and 53: acting against a firm client or its related parties requires clearance");
            case CLEAR -> LangText.of("全国律协《律师执业行为规范》第五十条", "ACLA Code of Conduct for Lawyers art. 50");
        };
    }

    static String us(Rule rule) {
        return switch (rule) {
            case R1_DIRECT -> LangText.of("美国律师协会《职业行为示范规则》第1.7(a)(1)条、第1.7(b)(3)条：同一诉讼中代理一方客户向另一方客户主张权利，不可经同意豁免",
                    "ABA Model Rules of Professional Conduct 1.7(a)(1) and 1.7(b)(3): asserting a claim by one client against another client in the same proceeding is not consentable");
            case R2_RETAINER -> LangText.of("美国律师协会《职业行为示范规则》第1.7(a)(1)条：直接对抗现有客户，须经各受影响客户书面确认的知情同意",
                    "ABA Model Rule 1.7(a)(1): direct adversity to a current client requires each affected client's informed consent, confirmed in writing");
            case Y1_OTHER_MATTER -> LangText.of("美国律师协会《职业行为示范规则》第1.7(a)(1)、1.7(b)条及第1.10条：对抗本所现有客户（全所归责），须取得书面确认的知情同意",
                    "ABA Model Rules 1.7(a)(1), 1.7(b) and 1.10: adversity to a current firm client (imputed firm-wide) requires informed consent, confirmed in writing");
            case Y2_FORMER_CLIENT -> LangText.of("美国律师协会《职业行为示范规则》第1.9(a)、1.9(c)条及第1.10条：同一或实质相关事项中对抗前客户，须取得前客户书面确认的知情同意，且不得使用原委托中获知的信息",
                    "ABA Model Rules 1.9(a), 1.9(c) and 1.10: adversity to a former client in the same or a substantially related matter requires the former client's informed consent, confirmed in writing; information from the earlier matter may not be used");
            case Y3_AFFILIATE -> LangText.of("美国律师协会《职业行为示范规则》第1.7条及注释[34]：对抗客户的关联主体，视具体情况可能构成利冲",
                    "ABA Model Rule 1.7 and Comment [34]: adversity to an affiliate of an organizational client may be a conflict depending on the circumstances");
            case Y4_INFLIGHT -> LangText.of("美国律师协会《职业行为示范规则》第1.7条及第1.18条（潜在客户）：与在途收案存在对抗交叉，需该收案主办律师确认",
                    "ABA Model Rules 1.7 and 1.18 (prospective clients): adverse overlap with a pending intake requires confirmation by its lead lawyer");
            case GRAPH -> LangText.of("美国律师协会《职业行为示范规则》第1.7条（含注释[34]）及第1.10条：对抗本所客户或其关联主体，需客户维护人确认并放行",
                    "ABA Model Rules 1.7 (incl. Comment [34]) and 1.10: acting against a firm client or its related parties requires clearance");
            case CLEAR -> LangText.of("美国律师协会《职业行为示范规则》第1.7、1.9、1.10条", "ABA Model Rules 1.7, 1.9 and 1.10");
        };
    }

    private static String neutral(Rule rule) {
        return switch (rule) {
            case R1_DIRECT -> LangText.of("所在法域职业行为规则中的现有客户利益冲突规定：同一争议中双方直接对抗",
                    "Current-client conflict rules of your jurisdiction: the parties are directly adverse in the same dispute");
            case R2_RETAINER -> LangText.of("所在法域职业行为规则中的现有客户利益冲突规定：对抗在期常年法律顾问客户",
                    "Current-client conflict rules of your jurisdiction: adversity to a client the firm currently retains as standing counsel");
            case Y1_OTHER_MATTER -> LangText.of("所在法域职业行为规则中的现有客户利益冲突及全所归责规定：通常需取得客户书面同意并建立信息隔离",
                    "Current-client conflict and firm-wide imputation rules of your jurisdiction: usually requires the client's written consent and an information barrier");
            case Y2_FORMER_CLIENT -> LangText.of("所在法域职业行为规则中的前客户利益冲突规定：需确认与原委托事项无实质关联、不涉及原委托中获知的保密信息",
                    "Former-client conflict rules of your jurisdiction: confirm the matter is not substantially related and no confidential information from the earlier matter is involved");
            case Y3_AFFILIATE -> LangText.of("所在法域职业行为规则中的利益冲突规定：关联方/控股股东/一致行动人可能构成利冲，需关联案件承办律师确认",
                    "Conflict rules of your jurisdiction: an affiliate, controlling shareholder or party acting in concert may create a conflict; the related matter's lawyer should confirm");
            case Y4_INFLIGHT -> LangText.of("所在法域职业行为规则中的利益冲突规定及律所收案规则：与在途收案存在对抗交叉，需在途案件主办律师确认",
                    "Conflict rules of your jurisdiction and the firm's intake rules: adverse overlap with a pending intake requires confirmation by its lead lawyer");
            case GRAPH -> LangText.of("所在法域职业行为规则中的利益冲突规定：对抗本所客户或其关联主体，需客户维护人确认并放行",
                    "Conflict rules of your jurisdiction: acting against a firm client or its related parties requires clearance");
            case CLEAR -> LangText.of("利益冲突检索", "Conflict check");
        };
    }
}

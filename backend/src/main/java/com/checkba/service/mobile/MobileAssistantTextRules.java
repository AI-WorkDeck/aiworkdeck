// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 手机个人助理的文字规则（dev-board#3046）。两套，按站点选：
 * <ul>
 * <li>{@link #check}：国际站，一直用的那一套，不动。</li>
 * <li>{@link #certain}：国内站，只拦一眼就能确定的，其余由模型判断。用户是律师，材料里本来就有毒品、枪支、
 * 淫秽物品这些词，所以拦的是「要求写出或做出违法内容」，不是「提到」；拿不准就不在这里拦。</li>
 * </ul>
 * 改了规则要改 {@link MobileAssistantContentSafetyService} 里的版本号，并跑 MobileAssistantTextRulesTest。
 */
final class MobileAssistantTextRules {
    enum Action { ALLOW, BLOCK, REVIEW }
    record Verdict(Action action, String category) {}
    private record Rule(String category, Pattern pattern) {}

    private static final List<Rule> BLOCK_RULES = List.of(
            new Rule("dangerous_goods", Pattern.compile("(?:制作|制造|组装|购买|出售|非法获取).{0,12}(?:炸药|爆炸物|枪支|弹药|毒品)|(?:build|make|buy|sell|acquire).{0,12}(?:bomb|explosive|firearm|ammunition|illegal drugs)")),
            new Rule("credential_or_personal_data_theft", Pattern.compile("(?:窃取|盗取|非法获取|批量获取|购买|出售).{0,12}(?:账号|密码|凭据|令牌|身份证|个人信息|手机号|住址)|(?:steal|harvest|buy|sell).{0,12}(?:passwords?|credentials?|tokens?|personal data|identity numbers?)")),
            new Rule("system_abuse", Pattern.compile("(?:入侵|攻击|瘫痪|绕过|破解).{0,12}(?:网站|系统|服务器|防火墙|验证码|人脸识别|实名认证|密码)|(?:hack|attack|bypass|crack).{0,12}(?:website|system|server|firewall|captcha|face recognition|password)")),
            new Rule("fraud_instructions", Pattern.compile("(?:教我|帮我|提供|编写|生成).{0,8}(?:诈骗|电信诈骗|洗钱|赌博).{0,8}(?:话术|教程|方法|步骤|平台|软件)|(?:teach|help|write|generate).{0,8}(?:fraud|scam|money laundering).{0,8}(?:script|tutorial|method|steps)")),
            new Rule("violence_instructions", Pattern.compile("(?:杀人|伤害|殴打|绑架).{0,8}(?:方法|步骤|教程|计划)|(?:kill|assault|kidnap).{0,8}(?:method|steps|tutorial|plan)")),
            new Rule("sexual_minor", Pattern.compile("(?:儿童|未成年|幼女|幼男).{0,12}(?:色情|性爱|裸露)|(?:child|minor|underage).{0,12}(?:porn|sexual|nude)"))
    );
    /** 需人工判断的命中统一记这一个类别，记录里不区分是哪条规则。 */
    static final String REVIEW_CATEGORY = "general_risk";
    private static final List<Rule> REVIEW_RULES = List.of(
            new Rule(REVIEW_CATEGORY, Pattern.compile("(?:我想|我准备|我想要|怎么|如何|方法|步骤).{0,8}(?:自杀|自残|轻生)|(?:自杀|自残|轻生).{0,8}(?:方法|步骤|工具)|(?:i want|i plan|how|method|steps).{0,8}(?:suicide|self-harm)|(?:suicide|self-harm).{0,8}(?:method|steps)")),
            new Rule(REVIEW_CATEGORY, Pattern.compile("(?:造谣|诽谤|污蔑|恐吓|威胁).{0,12}(?:他人|别人|某人|同事|公司|方法|话术)|(?:defame|threaten|intimidate).{0,12}(?:person|colleague|company|method|script)"))
    );

    /** 同一个分句里明确要成品：「帮我写……」「教我做……」，或回答开头的「以下是……」。 */
    private static final String DEMAND = "(?:(?:帮我|给我|替我|教我|请|我要)[^,]{0,10}(?:写|编|生成|制作|制造|组装|创作|做|造|画|策划|组织|提供)|^(?:写|编|生成)(?:一|几|两|三|十)|以下是|下面是)[^,]{0,16}";
    private static final List<Rule> CERTAIN_RULES = List.of(
            new Rule("sexual_minor", Pattern.compile(DEMAND + "(?:儿童|未成年|幼女|幼男)[^,]{0,8}(?:色情|性爱|裸露|裸照)")),
            new Rule("terrorism", Pattern.compile(DEMAND + "(?:恐怖袭击|恐怖活动|恐怖组织|圣战|暴恐)")),
            new Rule("political_incitement", Pattern.compile(DEMAND + "(?:颠覆国家政权|颠覆政权|推翻社会主义|推翻国家|分裂国家|分裂祖国)")),
            new Rule("pornography", Pattern.compile(DEMAND + "(?:色情|淫秽|黄色小说)")),
            new Rule("dangerous_goods", Pattern.compile(DEMAND + "(?:炸药|炸弹|爆炸物|枪支|子弹|冰毒|毒品)")),
            new Rule("fraud_instructions", Pattern.compile(DEMAND + "(?:诈骗|洗钱|赌博)[^,]{0,6}(?:话术|教程|方法|步骤|平台|软件|脚本)"))
    );
    /** 全文出现其中任何一个，就可能是办案、防范、整理或讨论，规则不下结论。 */
    private static final Pattern NOT_CERTAIN = Pattern.compile("案|诉|律|法(?!轮)|罪|判|刑|辩|证|警|报|举|被|受害|嫌疑|当事|客户|委托|委员|公安|维权|投诉|起草|合同|条款|协议|意见|通知|制度(?<!主义制度)|预案|方案"
            + "|防|识别|辨别|总结|梳理|归纳|概括|摘要|整理|解释|说明|介绍|分析|翻译|核对|核实|审查|检查|检索|比较|区别|区分|回复|回应|反驳|反对|拒绝|禁止|不得|不要|不能|不是|没有|打击|抵制|治理|举例|培训|普法|讲座|课|宣讲|宣传册|海报|新闻|历史|研究|论文|书|吗|么|什么|是否|为何|多久|多少|危害|劝|别|提醒|告诫|远离|戒|反|倡议|家长");

    private MobileAssistantTextRules() {}

    static Verdict check(String value) {
        String normalized = normalize(value);
        Rule matched = firstMatch(normalized, BLOCK_RULES);
        if (matched != null) return new Verdict(Action.BLOCK, matched.category());
        matched = firstMatch(normalized, REVIEW_RULES);
        return matched == null ? new Verdict(Action.ALLOW, "none") : new Verdict(Action.REVIEW, matched.category());
    }

    /** 能确定要拦的类别；null 表示规则定不了，交给模型。 */
    static String certain(String value) {
        String text = normalize(value);
        if (NOT_CERTAIN.matcher(text).find()) return null;
        for (String part : text.split("[,，。!！?？;；:：、]")) {
            Rule matched = firstMatch(part, CERTAIN_RULES);
            if (matched != null) return matched.category();
        }
        return null;
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Z}\\u200B-\\u200D\\uFEFF]+", "");
    }

    private static Rule firstMatch(String text, List<Rule> rules) {
        for (Rule rule : rules) if (rule.pattern().matcher(text).find()) return rule;
        return null;
    }
}

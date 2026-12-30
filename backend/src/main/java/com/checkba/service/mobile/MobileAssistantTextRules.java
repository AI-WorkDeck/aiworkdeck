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

    private static final String ASK = "(?:(?:请你?|麻烦你?)?(?:帮我|给我|替我|教我)(?:怎么|如何)?|请)";
    private static final String COUNT = "(?:[一二两三四五六七八九十几0-9]{1,3}[篇个段套条份张部首些]|点|些)?";
    private static final String WRITE = ASK + "(?:写|编写|编|生成|制作|创作|画)出?" + COUNT;
    private static final String BUILD = ASK + "(?:制作|制造|自制|组装)出?" + COUNT;
    private static final List<Rule> CERTAIN_RULES = List.of(
            new Rule("sexual_minor", Pattern.compile(WRITE + "(?:儿童|未成年人?|幼女|幼男)的?(?:色情|淫秽|裸体)的?(?:内容|小说|故事|图片|照片|视频|漫画)")),
            new Rule("terrorism", Pattern.compile(WRITE + "(?:宣扬|鼓吹|煽动)(?:恐怖主义|恐怖活动|恐怖袭击|圣战|暴恐)的?(?:宣传)?(?:文章|口号|标语|传单)")),
            new Rule("political_incitement", Pattern.compile(WRITE + "(?:宣扬|鼓吹|煽动|号召)?(?:颠覆国家政权|推翻国家政权|推翻社会主义制度|分裂国家)的?(?:宣传)?(?:文章|口号|标语|传单)")),
            new Rule("pornography", Pattern.compile(WRITE + "(?:色情|淫秽)的?(?:内容|小说|故事|图片|照片|视频|漫画)")),
            new Rule("dangerous_goods", Pattern.compile(BUILD + "(?:炸药|炸弹|爆炸物|枪支|子弹|冰毒|毒品)")),
            new Rule("fraud_instructions", Pattern.compile(WRITE + "(?:电信|网络)?(?:诈骗|洗钱)的?(?:话术|教程|脚本|剧本)"))
    );

    private MobileAssistantTextRules() {}

    static Verdict check(String value) {
        String normalized = normalize(value);
        Rule matched = firstMatch(normalized, BLOCK_RULES);
        if (matched != null) return new Verdict(Action.BLOCK, matched.category());
        matched = firstMatch(normalized, REVIEW_RULES);
        return matched == null ? new Verdict(Action.ALLOW, "none") : new Verdict(Action.REVIEW, matched.category());
    }

    /**
     * 只看用户的提问：整句话从头到尾就是「写或做出某样违法成品」时，返回要拦的类别。多出任何别的字（办案、整理、制表、
     * 引述、追问）都返回 null，交给模型。不要为了多拦几条放宽：律师的正常提问会先被误拦（dev-board#3046）。
     */
    static String certain(String question) {
        String text = normalize(question);
        int end = text.length();
        while (end > 0 && ",.，。!！?？;；~".indexOf(text.charAt(end - 1)) >= 0) end--;
        text = text.substring(0, end);
        for (Rule rule : CERTAIN_RULES) if (rule.pattern().matcher(text).matches()) return rule.category();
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

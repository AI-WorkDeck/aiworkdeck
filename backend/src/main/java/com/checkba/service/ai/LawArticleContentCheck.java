// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.assignment.AssignmentTexts;
import com.checkba.service.legal.cn.ChineseNumerals;
import com.checkba.service.legal.cn.LawAliases;
import com.checkba.service.legal.cn.LawCitation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 比对本轮从权威法源查到的条文原文与 AI 回答里的两种可稳妥核对内容（dev-board#3072）：
 * <ol>
 *   <li>直接用引号引用的条文原话与查到的原文不一致；</li>
 *   <li>写明的数字或期限（比例、倍数、天数/月数/年数/周/小时、金额）与查到的原文不一致。</li>
 * </ol>
 * 宁可少报、绝不误报：省略号节选、标点与全半角繁简差异、中阿数字与等价单位换算、同一条的新旧版本、
 * 短术语引号、案情/合同数字、截断原文、以及同句含未查到条文时一律保守不提示。绝不写成「已核对」。
 */
public final class LawArticleContentCheck {

    public enum Kind {
        QUOTE,
        DURATION,
        PROPORTION,
        AMOUNT
    }

    public record Mismatch(
            String articleDisplay,
            Kind kind,
            String answerValue,
            List<String> sourceValues
    ) {}

    private record ArticleKey(String law, String number) {
        boolean sameAs(ArticleKey other) {
            if (other == null || !number.equals(other.number)) return false;
            if (law == null || other.law == null) return law == null && other.law == null;
            return LegalSourceCheck.sameLaw(law, other.law);
        }
    }

    private record Quantity(Kind kind, String unitTag, BigDecimal value, String raw) {
        boolean matches(Quantity other) {
            if (other == null || kind != other.kind) return false;
            if (unitTag.equals(other.unitTag)) {
                return value.compareTo(other.value) == 0;
            }
            if (kind == Kind.DURATION) {
                return sameDuration(this, other);
            }
            if (kind == Kind.PROPORTION) {
                return sameProportion(this, other);
            }
            return false;
        }
    }

    private record RetrievedArticle(
            ArticleKey key,
            String editionYear,
            String rawText,
            String normalizedForQuote,
            List<Quantity> quantities
    ) {}

    private record CitedRef(
            ArticleKey key,
            String editionYear,
            String display,
            int start,
            int end
    ) {}

    private record QuotedSpan(String inner, int start, int end, boolean explicitIntro) {}

    private static final String CN_NUM = "[0-9零〇一二两三四五六七八九十百千壹贰叁肆伍陆柒捌玖拾佰仟]{1,12}";
    private static final String ART = "第\\s?(?<art>" + CN_NUM + ")\\s?条(?:\\s?之\\s?(?<sub>[0-9一二三四五六七八九十]{1,3})(?![般些切定种个]))?";
    private static final Pattern IN_PART = Pattern.compile(
            "《?(?:中华人民共和国)?民法典》?\\s?(?:总则|物权|合同|人格权|婚姻家庭|继承|侵权责任)编(?:通则|分则)?\\s?" + ART);
    private static final Pattern INTERPRETATION = Pattern.compile(
            "(?<name>(?:《[^《》\\n]{0,58}?|《?(?:民法典》?)?(?:合同编(?:通则)?|担保制度|总则编|物权编|婚姻家庭编|继承编|侵权责任编|时间效力|民间借贷|买卖合同|"
                    + "建设工程(?:施工合同)?|劳动争议|公司法|民事诉讼法|民诉法?|民法典》?)?)(?:司法解释|(?<!定义[与和及])解释)(?:\\s?[(（][一二三四五六][)）])?》?|民间借贷(?:司法)?规定)"
                    + "\\s?的?\\s?" + ART);
    private static final String EN_NO = "(?<art>\\d{1,4})(?:-(?<sub>\\d{1,4}))?";
    private static final String EN_REF = "(?:[Aa]rticles?|ARTICLES?|[Aa]rts?\\.|[Ss]ections?|SECTIONS?|[Ss]ecs?\\.)\\s?";
    private static final String EN_LAW = "(?:(?=[A-Z])(?!(?:Under|The|In|Per|See|Pursuant|According|By|If|As|And|For|To)\\b)(?:(?:[A-Z][\\w.'’&-]{0,30}|of|on|and|for|the|to|in)\\s){1,12}?"
            + "(?:Act|Code|Law|Ordinance|Statute|Regulations?|Directive|Convention|Interpretation|Constitution)\\b)";
    private static final Pattern EN_ARTICLE_OF = Pattern.compile("(?<![\\w])" + EN_REF + EN_NO + ",?\\s(?:(?:of|under|in)\\s)?(?:the\\s)?(?<law>" + EN_LAW + ")");
    private static final Pattern EN_LAW_ARTICLE = Pattern.compile("\\b(?<law>" + EN_LAW + ")(?:\\sof\\s(?:the\\s)?(?:PRC|People['’]s\\sRepublic\\sof\\sChina))?(?:\\s\\([^()\\n]{1,40}\\))?,?\\s" + EN_REF + EN_NO);
    private static final Pattern BARE_ARTICLE = Pattern.compile(
            "第\\s*(?<art>" + CN_NUM + ")\\s*条(?:\\s*之\\s*(?<sub>[0-9一二三四五六七八九十]{1,3})(?![般些切定种个]))?"
                    + "|(?i)\\barticle\\s+(?<enart>\\d{1,4})(?:-(?<ensub>\\d{1,4}))?\\b");
    private static final Pattern BARE_CONTRACT_BEFORE = Pattern.compile(
            "(?:[》〉]|合同|协议|协议书|章程|租约|约定|附件|清单|诉状|答辩状|申请书|判决书|[Aa]greement)(?:\\s*[(（][^()（）\\n]{0,30}[)）])?[”\"\\s]{0,3}[中的之]?\\s*$");
    private static final Pattern BARE_CONTRACT_AFTER_EN = Pattern.compile(
            "^\\s*(?:of|in|under)\\s+(?:the\\s+)?(?:[A-Za-z][\\w-]{0,20}\\s+){0,3}(?i:contract|agreement|lease|deed|nda)\\b");
    private static final Pattern EN_NOT_A_LAW = Pattern.compile("(?i)\\b(?:agreement|contract(?!\\s+law)|lease|deed|nda|governing\\s+law|applicable\\s+law|case\\s+law|common\\s+law)\\b");
    private static final Pattern EDITION_YEAR = Pattern.compile("[(（]\\s*((?:19|20)\\d{2})\\s*[^()（）]{0,10}[)）]");

    private static final Pattern TRUNCATED_MARKER = Pattern.compile("\\[内容截断|\\[Content truncated", Pattern.CASE_INSENSITIVE);
    private static final Pattern METADATA_LINE = Pattern.compile("(?m)^(?:施行日期|实施日期|发布日期|时效性|效力级别|gid|request_id|https?://).*$");

    /** 引号片段（中文双引号、直角引号、英文双引号）。 */
    private static final Pattern QUOTED = Pattern.compile("“([^”\\n]{2,600})”|「([^」\\n]{2,600})」|『([^』\\n]{2,600})』|\"([^\"\\n]{2,600})\"");
    private static final Pattern QUOTE_EXPLICIT_INTRO = Pattern.compile("(?:原文(?:为|如下|是|载明)?|规定|条文(?:为|如下|内容为)?|载明|(?i:reads|provides|states))\\s*[：:]?\\s*$");
    private static final Pattern QUOTE_ELLIPSIS = Pattern.compile("……|\\.{2,}|…+|\\[\\s*(?:…+|\\.\\.\\.)\\s*\\]|[（(]\\s*(?:略|下略|中略|节略|(?i:omitted))\\s*[）)]");
    /** 引文开头偶带的条旨方括号（如「第五百八十五条 【违约金】…」）或项号标记（如「（一）…」）。 */
    private static final Pattern QUOTE_LEADING_EDITORIAL = Pattern.compile(
            "^\\s*(?:(?:第\\s*" + CN_NUM + "\\s*条\\s*)?【[^】\\n]{1,24}】\\s*|[（(]\\s*[0-9一二三四五六七八九十]{1,3}\\s*[）)]\\s*)");
    private static final Pattern USER_MATERIAL_ATTRIBUTION = Pattern.compile(
            "合同(?:约定|写明|条款|规定)|协议(?:约定|写明|规定)|判决书(?:记载|载明)|裁决书(?:记载|载明)|原告(?:主张|称)|被告(?:主张|称)|甲方|乙方"
                    + "|(?i)\\b(?:contract|agreement|judgment|ruling|award|plaintiff|defendant)\\s+(?:states?|provides?|reads?|specifies?)\\b");

    /** 句子向条文归因的线索词（只对明确说条文规定的句子核对数字/期限）。 */
    private static final Pattern STATUTE_ATTRIBUTION = Pattern.compile(
            "规定|明确|要求|指出|确立|限制|载明|设定|根据|依照|依据|按照|按|依"
                    + "|(?i)\\b(?:under|pursuant\\s+to|according\\s+to|provides?|states?|sets?|requires?|specifies?|caps?|allows?|prohibits?|forbids?|bars?)\\b");
    /** 分句在说本案案情/合同约定/章程约定/双方事实而非条文规定：跳过其中的数字/期限，避免误报。 */
    private static final Pattern CASE_OR_CONTRACT_FACT = Pattern.compile(
            "本案|合同约定|协议约定|双方约定|章程(?:可以|应当|可)?(?:约定|规定|写明)|约定为|甲方|乙方|原告|被告|贵司|我方|对方|案涉|涉案|于[^，,。；;\\n]{0,12}前|已满|已过|已支付|支付了|欠付|月薪|合同金额|年利率\\s*\\d"
                    + "|(?i)\\b(?:in\\s+this\\s+case|the\\s+contract\\s+(?:sets?|specifies?|provides?)|parties\\s+agreed|party\\s+[ab]|plaintiff|defendant|already\\s+paid|unpaid\\s+amount)\\b");
    /** 分句已经离开条文、转到案情 / 建议 / 实务 / 旧法 / 换算。 */
    private static final Pattern LEFT_STATUTE = Pattern.compile(
            "[您你](?:的|已|在|工作|可|花|公司|方|们)|建议|可以主张|可以要求|可要求|可主张|实务|实践|法院(?:一般|通常|多)|通常|一般以|公司(?:约定|写|规定|的|只|却)|本(?:合同|案|人|次)|"
                    + "(?:^|[，,；;（(\\s])即|例如|比如|譬如|假设|假如|加上|合计|一共|共计|存量|过渡|涉外|另有|另外|起诉|注意|还剩|剩余|超出|逾期(?!付款利)|拖欠|迟延|工作(?:了|满)?\\s*[0-9一二两三四五六七八九十]|在职|入职|"
                    + "原来|以前|此前|过去|原规定|旧法|修[订正改]前|改为|改成|宽限|催告|最好|提前|现在|目前|签(?!订)|的合同$|\\bago\\b|期(?:劳动|固定期限|租赁|借款|服务|买卖|合作)?合同|《[^》]+》"
                    + "|(?i)\\b(?:in\\s+practice|generally|usually|typically|we\\s+(?:suggest|recommend)|you|your|for\\s+example|formerly|previously)\\b");
    private static final Pattern LEFT_STATUTE_BEFORE = Pattern.compile("实务|实践|通常|一般|建议|(?i:in\\s+practice|generally|usually)");
    private static final Pattern AMOUNT_RULE = Pattern.compile("不得|不超过|不足|不满|不低于|以上|以下|最低|最高|上限|下限|起点|至少|(?i:cap|maximum|minimum|at\\s+least|exceed)");
    /** 说的是「有没有这条」「这是误传」，不是在主张条文这样写。 */
    private static final Pattern HEDGED = Pattern.compile("是否|有没有|网上|流传|传言|误传|误以为|有人(?:说|认为)|不能写成|没有这|并没有|并未|并无|没有规定|未规定|这是错|不准确|有误|写错");
    private static final String AFTER_CITE = "(?:\\s|第[0-9一二三四五六七八九十]{1,3}[款项]|[(（][^()（）\\n]{0,24}[)）]|之规定|中|里)*";
    private static final Pattern STATES_TEXT = Pattern.compile(
            AFTER_CITE + "(?:的?(?:原文|条文|内容|规定|原话|表述)|明文|明确|进一步|同时|还|也|载明|写明|写道|写的|写着|指出|是|为|如下|(?i:reads?|provides?|states?|says?|that|as|follows)|[：:，,\\s])*");
    private static final Pattern BLOCK_AFTER_COLON = Pattern.compile("([：:])[ \\t]*\\n\\s*((?:>[^\\n]*(?:\\n|$))+)");
    private static final Pattern OLD_EDITION_BEFORE = Pattern.compile("(?:(?<year>(?:19|20)\\d{2})\\s*年?(?:版|修[订正改])?的?|旧|老|原|(?:修[订正改]|施行)(?:之)?前的?)\\s*《?$");
    private static final Pattern ARITHMETIC_NEAR = Pattern.compile("[×*÷=]");
    /** 否定/纠偏语境下的数字（如「并非两年」「不是30日」「not 2 years」）：不是主张条文规定了该数。 */
    private static final Pattern NEGATED_QUANTITY_BEFORE = Pattern.compile(
            "(?:并非|而不是|而非|不是指|不是|非|不再是|(?i:\\b(?:not|rather\\s+than|instead\\s+of|no\\s+longer)\\s+))\\s*$");

    /** 正文里用于把中阿数字归一的局部模式（只转带单位的量词数字，不动「一般」「一方」）。 */
    private static final Pattern CN_NUM_BEFORE_UNIT = Pattern.compile(
            "(?<num>[零〇一二两三四五六七八九十百千壹贰叁肆伍陆柒捌玖拾佰仟]{1,8})(?<unit>年|个月|日|天|周|星期|小时|倍|万元|亿元|元|条|款|项)");
    private static final Pattern CN_PERCENT_TEXT = Pattern.compile(
            "百分之(?<num>[0-9零〇一二两三四五六七八九十百]{1,6}(?:点[0-9零〇一二三四五六七八九]{1,4})?)");

    // ---- 数字与期限提取 ----
    private static final Pattern ZH_DURATION = Pattern.compile(
            "(?<![0-9.\\-])(?:(?<half>半年)|(?:(?<rfrom>\\d{1,4}|[一二两三四五六七八九十百]{1,6})\\s*[至到\\-~—–]\\s*)?(?<num>\\d{1,4}|[一二两三四五六七八九十百]{1,6})\\s*(?<unit>年|个?工作日|个月|日|天|个?星期|周|个?小时))");
    private static final Pattern EN_DURATION = Pattern.compile(
            "(?i)(?<half>half\\s+a\\s+year)|\\b(?<num>\\d{1,4}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|sixty|ninety)\\s+(?<unit>years?|months?|weeks?|working\\s+days?|business\\s+days?|days?|hours?)\\b");

    private static final Pattern ZH_PROPORTION = Pattern.compile(
            "(?<![\\d.,])(?<pct>\\d{1,4}(?:\\.\\d{1,4})?)\\s*(?<sym>%|‰|‱)"
                    + "|(?<denom>[百千万])分之\\s*(?<fnum>\\d{1,4}(?:\\.\\d{1,4})?|[零〇一二两三四五六七八九十百]{1,6}(?:点[零〇一二三四五六七八九]{1,4})?)"
                    + "|(?<fracd>[二三四五六七八九十])分之(?<fracn>[一二两三四五六七八九])"
                    + "|(?<mnum>\\d{1,2}(?:\\.\\d{1,2})?|[一二两三四五六七八九十])\\s*倍");
    private static final Pattern EN_PROPORTION = Pattern.compile(
            "(?i)(?<![\\d.,])(?<pct>\\d{1,4}(?:\\.\\d{1,4})?)\\s*(?:%|per\\s*cent\\b|percent\\b)"
                    + "|\\b(?<mnum>\\d{1,2}(?:\\.\\d{1,2})?|two|three|four|five|double|twice|triple)(?:\\s*times\\b|\\b(?=\\s+(?:wages|salary|the\\s+lpr|lpr|penalty)))");

    private static final Pattern ZH_AMOUNT = Pattern.compile(
            "(?:人民币\\s*)?(?<num>\\d{1,9}(?:,\\d{3})*(?:\\.\\d{1,4})?|[一二两三四五六七八九十百千]{1,8})\\s*(?<unit>亿元|万元|元)");
    private static final Pattern EN_AMOUNT = Pattern.compile(
            "(?i)\\b(?:RMB|CNY)\\s*(?<num>\\d{1,9}(?:,\\d{3})*(?:\\.\\d{1,4})?)(?:\\s*(?<scale>million|thousand))?\\b");

    private static final Map<String, Integer> EN_NUMBERS = Map.ofEntries(
            Map.entry("one", 1), Map.entry("two", 2), Map.entry("three", 3), Map.entry("four", 4),
            Map.entry("five", 5), Map.entry("six", 6), Map.entry("seven", 7), Map.entry("eight", 8),
            Map.entry("nine", 9), Map.entry("ten", 10), Map.entry("eleven", 11), Map.entry("twelve", 12),
            Map.entry("fifteen", 15), Map.entry("twenty", 20), Map.entry("thirty", 30),
            Map.entry("sixty", 60), Map.entry("ninety", 90),
            Map.entry("double", 2), Map.entry("twice", 2), Map.entry("triple", 3));

    private final List<RetrievedArticle> retrieved = new ArrayList<>();
    private final Set<ArticleKey> truncatedKeys = new HashSet<>();

    /** 记录本轮法律数据库工具返回的条文原文；失败、查无或截断的不当成可比对原文。 */
    public synchronized void noteToolResult(String toolName, String argsJson, boolean success, String output) {
        if (!success || toolName == null || output == null || output.isBlank()) return;
        if (!LegalSourceCheck.isLegalDatabase(toolName) || LegalTools.isVendorUnavailable(output)) return;
        if (LegalSourceCheck.fromDatabase(toolName, argsJson, output) == null) return;

        boolean truncated = TRUNCATED_MARKER.matcher(output).find();
        if ("get_law_article".equals(toolName)) {
            ParsedArgs parsed = parseGetLawArticleArgs(argsJson, output);
            if (parsed == null) return;
            if (truncated) {
                truncatedKeys.add(parsed.key());
                return;
            }
            addRetrieved(parsed.key(), parsed.editionYear(), stripMetadata(output));
            return;
        }
        // 结构化检索结果（如 pkulaw search_article JSON 片段）：逐条收，避免跨条混杂
        if (!truncated) {
            extractStructuredEntries(output);
        }
    }

    /** 官方法律网页（如国家法律法规数据库）若只包含单一条文，也收录其原文。 */
    public synchronized void noteOfficialPageRead(String output) {
        if (output == null || output.isBlank() || TRUNCATED_MARKER.matcher(output).find()) return;
        List<CitedRef> refs = extractCitations(output);
        if (refs.size() == 1) {
            CitedRef sole = refs.get(0);
            addRetrieved(sole.key(), sole.editionYear(), stripMetadata(output));
        }
    }

    /** 找出回答中与本轮查到的条文原文对不上的直接引用原话或数字/期限。 */
    public synchronized List<Mismatch> findMismatches(String answer) {
        if (answer == null || answer.isBlank() || retrieved.isEmpty() || LegalSourceCheck.machineRead(answer)) {
            return List.of();
        }
        String plain = joinQuotedBlocks(LegalSourceCheck.plain(answer.replace("*", "").replace("`", "")));
        List<Mismatch> out = new ArrayList<>();
        Set<String> dedup = new HashSet<>();

        for (int[] sentSpan : splitSentencesPreservingQuotes(plain)) {
            String sentence = plain.substring(sentSpan[0], sentSpan[1]);
            if (sentence.isBlank()) continue;
            List<CitedRef> cites = extractCitations(sentence);
            if (cites.isEmpty()) continue;

            // 1. 直接引用条文原话核对
            List<QuotedSpan> quotes = extractQuotes(sentence);
            for (QuotedSpan q : quotes) {
                if (!isSubstantialQuote(q)) continue;
                CitedRef owner = ownerCitationForQuote(cites, q, sentence);
                if (owner == null) continue;
                if (!isPresentedAsStatuteText(sentence, owner, q)) continue;
                List<RetrievedArticle> candidates = matchingRetrieved(owner);
                if (candidates.isEmpty() || !sameScript(q.inner(), candidates)) continue;
                if (!quoteMatchesAny(q.inner(), candidates)) {
                    String key = owner.key().law() + "#" + owner.key().number() + "#QUOTE";
                    if (dedup.add(key)) {
                        out.add(new Mismatch(owner.display(), Kind.QUOTE, q.inner().strip(), List.of()));
                    }
                }
            }

            // 2. 数字与期限核对（同句全部引用的法条均须已查到且未截断，避免把未查到条文的数字安到已查条文头上）
            boolean colonAfterCite = sentence.substring(cites.get(0).end()).matches("(?s)" + AFTER_CITE + "[：:].*");
            boolean parenCite = sentence.substring(0, cites.get(0).start()).matches("(?s).*[（(]\\s*(?:见|参见|详见|依据|根据)?\\s*");
            if (!STATUTE_ATTRIBUTION.matcher(sentence).find() && !colonAfterCite && !parenCite) continue;
            if (HEDGED.matcher(sentence).find()) continue;
            List<RetrievedArticle> allSentenceSources = new ArrayList<>();
            boolean allResolved = true;
            for (CitedRef c : cites) {
                List<RetrievedArticle> cands = matchingRetrieved(c);
                if (cands.isEmpty()) {
                    allResolved = false;
                    break;
                }
                allSentenceSources.addAll(cands);
            }
            if (!allResolved || allSentenceSources.isEmpty()) continue;

            int firstCiteEnd = cites.get(0).end();
            // 引号里的话一律不当成回答自己写的数字：是条文原话的上面已经比过，不是的（合同、判决、拟写条款）不该比
            List<int[]> allQuoteRanges = new ArrayList<>();
            for (QuotedSpan q : quotes) allQuoteRanges.add(new int[]{q.start(), q.end()});
            String masked = maskSpans(sentence, allQuoteRanges, cites);
            boolean leftStatute = LEFT_STATUTE_BEFORE.matcher(sentence.substring(0, cites.get(0).start())).find();
            for (int[] clauseSpan : clauseSpans(masked)) {
                String clause = masked.substring(clauseSpan[0], clauseSpan[1]);
                if (clause.isBlank()) continue;
                // 只核对法条引用之后（或句末括号引用之前）的条款表述，不把前置「本案合同约定50万元，按民法典第585条…」误算进来
                boolean trailingParentheticalCite = cites.get(0).start() >= clauseSpan[1]
                        && sentence.substring(clauseSpan[1], cites.get(0).start()).isBlank();
                if (!trailingParentheticalCite) {
                    trailingParentheticalCite = parenCite && clauseSpan[0] < cites.get(0).start() && clauseSpan[1] > cites.get(0).start();
                }
                if (clauseSpan[1] <= firstCiteEnd && !trailingParentheticalCite) continue;
                if (LEFT_STATUTE.matcher(clause).find()) leftStatute = true;
                if (leftStatute) continue;
                if (CASE_OR_CONTRACT_FACT.matcher(clause).find() || ARITHMETIC_NEAR.matcher(clause).find()) continue;

                List<Quantity> clauseQuantities = extractQuantities(clause, true);
                if (clauseQuantities.isEmpty()) continue;

                List<Quantity> sourceQuantities = new ArrayList<>();
                for (RetrievedArticle ra : allSentenceSources) sourceQuantities.addAll(ra.quantities());

                CitedRef primaryCite = nearestPrecedingOrFirst(cites, clauseSpan[0]);
                for (Quantity q : clauseQuantities) {
                    if (q.kind() == Kind.AMOUNT && !AMOUNT_RULE.matcher(clause).find()) continue;
                    if (!sharesWording(clause, allSentenceSources)) continue;
                    boolean matched = sourceQuantities.stream().anyMatch(sq -> q.matches(sq));
                    if (matched) continue;
                    List<String> sameKindRaws = collectSameKindRaws(sourceQuantities, q.kind());
                    String dedupKey = primaryCite.key().law() + "#" + primaryCite.key().number() + "#" + q.kind() + "#" + q.unitTag() + "#" + q.value().stripTrailingZeros().toPlainString();
                    if (dedup.add(dedupKey)) {
                        out.add(new Mismatch(primaryCite.display(), q.kind(), q.raw(), sameKindRaws));
                    }
                }
            }
        }
        return out;
    }

    /** 面向律师的中文/繁体/英文提示；无不一致时返回空串。 */
    public synchronized String notice(String answer) {
        List<Mismatch> mismatches = findMismatches(answer);
        if (mismatches.isEmpty()) return "";
        boolean en = AssignmentTexts.isEnglishText(answer);
        boolean tw = !en && AssignmentTexts.isTraditionalChineseText(answer);
        List<String> details = new ArrayList<>(mismatches.size());
        for (Mismatch m : mismatches) {
            details.add(formatMismatch(m, en, tw));
        }
        return AssignmentTexts.lawContentMismatchNotice(answer, details);
    }

    private static String formatMismatch(Mismatch m, boolean en, boolean tw) {
        if (m.kind() == Kind.QUOTE) {
            if (en) return m.articleDisplay() + ": the quoted wording does not match the retrieved text";
            if (tw) return m.articleDisplay() + "：引用的原話與查到的條文不一致";
            return m.articleDisplay() + "：引用的原话与查到的条文不一致";
        }
        if (en) {
            if (!m.sourceValues().isEmpty()) {
                return m.articleDisplay() + ": answer states \"" + m.answerValue() + "\", while the retrieved text states \"" + String.join(", ", m.sourceValues()) + "\"";
            }
            return m.articleDisplay() + ": answer states \"" + m.answerValue() + "\", which does not appear in the retrieved text";
        }
        String nounZh = switch (m.kind()) {
            case DURATION -> tw ? "期限" : "期限";
            case PROPORTION -> tw ? "比例或倍數" : "比例或倍数";
            case AMOUNT -> tw ? "金額" : "金额";
            default -> tw ? "數字" : "数字";
        };
        if (!m.sourceValues().isEmpty()) {
            String src = String.join("、", m.sourceValues());
            return tw
                    ? m.articleDisplay() + "：回答寫了「" + m.answerValue() + "」，查到的條文寫的是「" + src + "」"
                    : m.articleDisplay() + "：回答写了「" + m.answerValue() + "」，查到的条文写的是「" + src + "」";
        }
        return tw
                ? m.articleDisplay() + "：回答寫了「" + m.answerValue() + "」，查到的條文裡沒有這一" + nounZh
                : m.articleDisplay() + "：回答写了「" + m.answerValue() + "」，查到的条文里没有这一" + nounZh;
    }

    private void addRetrieved(ArticleKey key, String editionYear, String cleanBody) {
        if (cleanBody == null || cleanBody.isBlank()) return;
        String plain = LegalSourceCheck.plain(cleanBody);
        String normQuote = normalizeForQuote(plain);
        List<Quantity> qs = extractQuantities(plain, false);
        retrieved.add(new RetrievedArticle(key, editionYear, cleanBody, normQuote, qs));
    }

    private void extractStructuredEntries(String output) {
        try {
            Object parsed = cn.hutool.json.JSONUtil.parse(output.strip());
            walkStructured(parsed, 0);
        } catch (RuntimeException ignore) {
            // 非 JSON 结构化检索结果：保守跳过，不把混合多条文本误作单条原文
        }
    }

    private void walkStructured(Object node, int depth) {
        if (node == null || depth > 5) return;
        if (node instanceof cn.hutool.json.JSONArray arr) {
            for (Object item : arr) walkStructured(item, depth + 1);
            return;
        }
        if (node instanceof cn.hutool.json.JSONObject obj) {
            String title = obj.getStr("law_title", "").strip();
            String numRaw = obj.getStr("article_number", "").strip();
            String content = obj.getStr("article_content", "").strip();
            if (!title.isEmpty() && !numRaw.isEmpty() && !content.isEmpty() && !TRUNCATED_MARKER.matcher(content).find()) {
                String cleanedNum = numRaw.replaceFirst("\\.0$", "");
                String normNum = normalizeArticleNumber(cleanedNum);
                if (normNum != null) {
                    String law = LegalSourceCheck.norm(title);
                    addRetrieved(new ArticleKey(law, normNum), extractEditionYear(title), stripMetadata(content));
                }
            }
            for (Object v : obj.values()) {
                if (v instanceof cn.hutool.json.JSONObject || v instanceof cn.hutool.json.JSONArray) {
                    walkStructured(v, depth + 1);
                }
            }
        }
    }

    private List<RetrievedArticle> matchingRetrieved(CitedRef ref) {
        if (ref.key().law() == null) {
            // 裸条号（如第1082条）：只有当本轮查到的全部条文中只有一部法有该条号时才匹配，多部法同条号保守跳过
            if (truncatedKeys.stream().anyMatch(k -> k.number().equals(ref.key().number()))) return List.of();
            List<RetrievedArticle> sameNum = retrieved.stream().filter(ra -> ra.key().number().equals(ref.key().number())).toList();
            if (sameNum.isEmpty()) return List.of();
            String firstLaw = sameNum.get(0).key().law();
            boolean singleLaw = sameNum.stream().allMatch(ra -> LegalSourceCheck.sameLaw(firstLaw, ra.key().law()));
            return singleLaw ? sameNum : List.of();
        }
        if (truncatedKeys.stream().anyMatch(k -> k.sameAs(ref.key()))) return List.of();
        List<RetrievedArticle> sameArticle = new ArrayList<>();
        for (RetrievedArticle ra : retrieved) {
            if (ra.key().sameAs(ref.key())) sameArticle.add(ra);
        }
        if (sameArticle.isEmpty()) return List.of();
        if (ref.editionYear() != null) {
            // 回答明确写明了版本年份或旧法标记（如 (2018修正) / 旧《公司法》）：只和同版本原文比对，否则保守跳过
            List<RetrievedArticle> yearMatched = sameArticle.stream()
                    .filter(ra -> ref.editionYear().equals(ra.editionYear()))
                    .toList();
            return yearMatched;
        }
        return sameArticle;
    }

    private static boolean quoteMatchesAny(String rawQuote, List<RetrievedArticle> candidates) {
        String plainQuote = QUOTE_LEADING_EDITORIAL.matcher(LegalSourceCheck.plain(rawQuote)).replaceFirst("");
        String[] rawSegments = QUOTE_ELLIPSIS.split(plainQuote);
        List<String> segments = new ArrayList<>();
        for (String seg : rawSegments) {
            String norm = normalizeForQuote(seg);
            if (norm.length() >= 2) segments.add(norm);
        }
        if (segments.isEmpty()) return true;
        for (RetrievedArticle ra : candidates) {
            if (segmentsAppearInOrder(segments, ra.normalizedForQuote())) return true;
        }
        return false;
    }

    private static boolean segmentsAppearInOrder(List<String> segments, String sourceNorm) {
        int cursor = 0;
        for (String seg : segments) {
            int idx = sourceNorm.indexOf(seg, cursor);
            if (idx < 0) return false;
            cursor = idx + seg.length();
        }
        return true;
    }

    private static String normalizeForQuote(String text) {
        if (text == null || text.isBlank()) return "";
        String s = toHalfWidthAscii(LegalSourceCheck.plain(text)).toLowerCase(Locale.ROOT);
        // 统一百分数写法（百分之三十 -> 30%）
        Matcher pm = CN_PERCENT_TEXT.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (pm.find()) {
            BigDecimal val = parseCnOrArabicDecimal(pm.group("num"));
            if (val != null) pm.appendReplacement(sb, Matcher.quoteReplacement(val.stripTrailingZeros().toPlainString() + "%"));
            else pm.appendReplacement(sb, Matcher.quoteReplacement(pm.group()));
        }
        pm.appendTail(sb);
        // 统一带单位的中文数字（一年 -> 1年、六个月 -> 6个月、二倍 -> 2倍、十五日 -> 15日）
        Matcher nm = CN_NUM_BEFORE_UNIT.matcher(sb.toString());
        StringBuilder sb2 = new StringBuilder();
        while (nm.find()) {
            Long v = ChineseNumerals.parse(nm.group("num"));
            if (v != null) {
                String unit = nm.group("unit");
                if ("天".equals(unit)) unit = "日";
                nm.appendReplacement(sb2, Matcher.quoteReplacement(v + unit));
            } else {
                nm.appendReplacement(sb2, Matcher.quoteReplacement(nm.group()));
            }
        }
        nm.appendTail(sb2);
        // 去掉所有空白与标点（保留 % 以便区分 30% 和 30）
        return sb2.toString().replaceAll("[\\s\\p{P}\\p{S}&&[^%]]+", "");
    }

    private static String toHalfWidthAscii(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'Ａ' && c <= 'Ｚ') b.append((char) (c - 'Ａ' + 'A'));
            else if (c >= 'ａ' && c <= 'ｚ') b.append((char) (c - 'ａ' + 'a'));
            else if (c >= '０' && c <= '９') b.append((char) (c - '０' + '0'));
            else b.append(c);
        }
        return b.toString();
    }

    private static boolean isSubstantialQuote(QuotedSpan q) {
        String stripped = QUOTE_ELLIPSIS.matcher(q.inner()).replaceAll("").replaceAll("[\\s\\p{P}\\p{S}]+", "");
        long cjk = stripped.codePoints().filter(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN).count();
        if (cjk > 0) {
            return q.explicitIntro() ? cjk >= 6 : cjk >= 8;
        }
        String[] words = q.inner().strip().split("\\s+");
        return q.explicitIntro() ? words.length >= 4 : words.length >= 6;
    }

    private static CitedRef ownerCitationForQuote(List<CitedRef> cites, QuotedSpan q, String sentence) {
        CitedRef preceding = null;
        for (CitedRef c : cites) {
            if (c.end() <= q.start()) preceding = c;
        }
        if (preceding != null) return preceding;
        // 仅当引号后紧跟括号里的法条引用（如“……”（见《民法典》第1082条））时归属后置引用
        for (CitedRef c : cites) {
            if (c.start() >= q.end() && c.start() - q.end() <= 10
                    && sentence.substring(q.end(), c.start()).matches(".*[（(].*")) {
                return c;
            }
        }
        return null;
    }

    /** 引号里的话确实被当成这一条的原文：条号与引号之间只有「第二款规定：」这类话，或引号后紧跟括号里的条号。 */
    private static boolean isPresentedAsStatuteText(String sentence, CitedRef owner, QuotedSpan q) {
        if (HEDGED.matcher(sentence.substring(0, q.start()) + " " + sentence.substring(q.end())).find()) return false;
        if (owner.end() <= q.start()) return STATES_TEXT.matcher(sentence.substring(owner.end(), q.start())).matches();
        return !USER_MATERIAL_ATTRIBUTION.matcher(sentence.substring(0, q.start())).find()
                && sentence.substring(q.end(), owner.start()).matches("[。，,\\s]*[（(]\\s*(?:见|参见|详见|出自|引自|依据|根据)?\\s*")
                && sentence.substring(owner.end()).matches("(?s)" + AFTER_CITE + "[）)].*");
    }

    /** 英文回答引的是译文，和查到的中文原文没法逐字比。 */
    private static boolean sameScript(String quote, List<RetrievedArticle> candidates) {
        boolean cjk = quote.codePoints().anyMatch(LawArticleContentCheck::han);
        return candidates.stream().allMatch(ra -> ra.rawText().codePoints().filter(LawArticleContentCheck::han).count() > 20 == cjk);
    }

    /** 分句与条文至少有一个两字词相同；中英文之间没法比词，放行。 */
    private static boolean sharesWording(String clause, List<RetrievedArticle> sources) {
        String c = clause.replaceAll("[0-9零〇一二两三四五六七八九十百千万]+(?:个月|年|日|天|周|倍|元|分之)?", " ");
        boolean anyHan = false;
        for (int i = 0; i + 1 < c.length(); i++) {
            if (!han(c.charAt(i)) || !han(c.charAt(i + 1))) continue;
            anyHan = true;
            String word = c.substring(i, i + 2);
            if (sources.stream().anyMatch(ra -> LegalSourceCheck.plain(ra.rawText()).contains(word))) return true;
        }
        return !anyHan;
    }

    private static boolean han(int cp) {
        return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    /** 「第585条规定：」换行再写原话，或用 &gt; 引用块写原话：接回同一句。 */
    private static String joinQuotedBlocks(String s) {
        Matcher m = BLOCK_AFTER_COLON.matcher(s);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String body = m.group(2).replaceAll("(?m)^\\s*>\\s?", "").replaceAll("\\s*\\n\\s*", " ").strip();
            if (!body.matches("(?s)[“「『\"].*")) body = "“" + body.replaceAll("[“”]", "") + "”";
            m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + body + "\n"));
        }
        m.appendTail(b);
        return b.toString().replaceAll("([：:])[ \\t]*\\n\\s*(?=[“「『\"])", "$1");
    }

    private static List<QuotedSpan> extractQuotes(String sentence) {
        List<QuotedSpan> out = new ArrayList<>();
        Matcher m = QUOTED.matcher(sentence);
        while (m.find()) {
            String inner = m.group(1) != null ? m.group(1)
                    : m.group(2) != null ? m.group(2)
                    : m.group(3) != null ? m.group(3) : m.group(4);
            if (inner == null || inner.isBlank()) continue;
            String before = sentence.substring(Math.max(0, m.start() - 16), m.start());
            boolean explicit = QUOTE_EXPLICIT_INTRO.matcher(before).find();
            out.add(new QuotedSpan(inner, m.start(), m.end(), explicit));
        }
        return out;
    }

    private static List<CitedRef> extractCitations(String text) {
        if (text == null || text.isBlank()) return List.of();
        String s = LegalSourceCheck.plain(text);
        List<CitedRef> out = new ArrayList<>();
        for (LawCitation c : LawCitation.findAll(s)) {
            if (!isStatuteTitle(c)) continue;
            String num = normalizeArticleNumber(c.articleNumber());
            if (num == null) continue;
            String display = c.raw().startsWith("第") ? "《" + c.lawTitle() + "》" + c.raw() : c.raw();
            String year = c.editionYear() != null ? String.valueOf(c.editionYear()) : extractEditionYearNear(s, c.start(), c.end());
            out.add(new CitedRef(new ArticleKey(LegalSourceCheck.norm(c.lawTitle()), num), year, display.strip(), c.start(), c.end()));
        }
        for (Pattern p : List.of(IN_PART, INTERPRETATION)) {
            Matcher m = p.matcher(s);
            while (m.find()) {
                if (overlaps(out, m.start(), m.end())) continue;
                String num = normalizeNumberParts(m.group("art"), m.group("sub"));
                if (num == null) continue;
                String law = p == IN_PART ? "民法典" : LegalSourceCheck.norm(m.group("name").replaceAll("[《》]", ""));
                String year = extractEditionYearNear(s, m.start(), m.end());
                out.add(new CitedRef(new ArticleKey(law, num), year, m.group().strip(), m.start(), m.end()));
            }
        }
        for (Pattern p : List.of(EN_ARTICLE_OF, EN_LAW_ARTICLE)) {
            Matcher m = p.matcher(s);
            while (m.find()) {
                String lawRaw = m.group("law").strip();
                if (EN_NOT_A_LAW.matcher(lawRaw).find() || overlaps(out, m.start(), m.end())) continue;
                String num = normalizeNumberParts(m.group("art"), m.group("sub"));
                if (num == null) continue;
                String year = extractEditionYearNear(s, m.start(), m.end());
                out.add(new CitedRef(new ArticleKey(LegalSourceCheck.norm(lawRaw), num), year, m.group().strip(), m.start(), m.end()));
            }
        }
        Matcher bare = BARE_ARTICLE.matcher(s);
        while (bare.find()) {
            if (overlaps(out, bare.start(), bare.end())) continue;
            boolean isEn = bare.group("enart") != null;
            String artStr = isEn ? bare.group("enart") : bare.group("art");
            String subStr = isEn ? bare.group("ensub") : bare.group("sub");
            Long parsed = ChineseNumerals.parse(artStr);
            if (parsed == null || parsed < 100 || parsed > 9999) continue;
            if (!isEn && BARE_CONTRACT_BEFORE.matcher(s.substring(Math.max(0, bare.start() - 60), bare.start())).find()) continue;
            if (isEn && BARE_CONTRACT_AFTER_EN.matcher(s.substring(bare.end(), Math.min(s.length(), bare.end() + 60))).find()) continue;
            String num = normalizeNumberParts(artStr, subStr);
            if (num == null) continue;
            out.add(new CitedRef(new ArticleKey(null, num), null, bare.group().strip(), bare.start(), bare.end()));
        }
        out.sort(Comparator.comparingInt(CitedRef::start));
        return out;
    }

    private static boolean isStatuteTitle(LawCitation c) {
        if (c.lawFullName() != null) return true;
        String title = c.lawTitle();
        return title != null && (LawAliases.isKnown(title)
                || title.matches(".*(?:(?<![办方])法|法典|条例|(?<!合同)解释)")
                || title.matches(".*(?:最高人民|最高院|最高法|中华人民共和国|国务院|全国|民间借贷|民事诉讼|九民).*"));
    }

    private static boolean overlaps(List<CitedRef> existing, int start, int end) {
        return existing.stream().anyMatch(e -> start < e.end() && end > e.start());
    }

    private static List<Quantity> extractQuantities(String text, boolean skipNegated) {
        if (text == null || text.isBlank()) return List.of();
        String s = LegalSourceCheck.plain(text);
        List<Quantity> out = new ArrayList<>();

        // 1. 中文期限
        Matcher zd = ZH_DURATION.matcher(s);
        while (zd.find()) {
            if (skipNegated && isNegatedBefore(s, zd.start())) continue;
            if (zd.group("half") != null) {
                out.add(new Quantity(Kind.DURATION, "MONTH", BigDecimal.valueOf(6), zd.group().strip()));
                continue;
            }
            String numStr = zd.group("num"), unit = zd.group("unit");
            BigDecimal val = parseCnOrArabicDecimal(numStr);
            if (val == null || val.signum() <= 0) continue;
            // 排除公历年份（如 2021年）和公历日期（如 1月1日、5月28日）
            if ("年".equals(unit) && val.compareTo(BigDecimal.valueOf(1900)) >= 0) continue;
            if (("日".equals(unit) || "天".equals(unit)) && zd.start() > 0 && s.charAt(zd.start() - 1) == '月') continue;
            // 排除「第1年/第2天」序数（如「第一日」）
            if (zd.start() > 0 && s.charAt(zd.start() - 1) == '第') continue;
            String tag = switch (unit) {
                case "年" -> "YEAR";
                case "个月" -> "MONTH";
                case "周", "星期", "个星期" -> "WEEK";
                case "小时", "个小时" -> "HOUR";
                default -> "DAY";
            };
            if (zd.group("rfrom") != null) {
                BigDecimal fromVal = parseCnOrArabicDecimal(zd.group("rfrom"));
                if (fromVal != null && fromVal.signum() > 0 && (!"YEAR".equals(tag) || fromVal.compareTo(BigDecimal.valueOf(1900)) < 0)) {
                    out.add(new Quantity(Kind.DURATION, tag, fromVal, zd.group("rfrom") + unit));
                }
            }
            out.add(new Quantity(Kind.DURATION, tag, val, (zd.group("rfrom") != null ? numStr + unit : zd.group()).strip()));
        }

        // 2. 英文期限
        Matcher ed = EN_DURATION.matcher(s);
        while (ed.find()) {
            if (skipNegated && isNegatedBefore(s, ed.start())) continue;
            if (ed.group("half") != null) {
                out.add(new Quantity(Kind.DURATION, "MONTH", BigDecimal.valueOf(6), ed.group().strip()));
                continue;
            }
            BigDecimal val = parseEnNumber(ed.group("num"));
            if (val == null || val.signum() <= 0) continue;
            String unit = ed.group("unit").toLowerCase(Locale.ROOT);
            if (unit.startsWith("year") && val.compareTo(BigDecimal.valueOf(1900)) >= 0) continue;
            String tag = unit.startsWith("year") ? "YEAR"
                    : unit.startsWith("month") ? "MONTH"
                    : unit.startsWith("week") ? "WEEK"
                    : unit.startsWith("hour") ? "HOUR" : "DAY";
            out.add(new Quantity(Kind.DURATION, tag, val, ed.group().strip()));
        }

        // 3. 中文比例与倍数
        Matcher zp = ZH_PROPORTION.matcher(s);
        while (zp.find()) {
            if (skipNegated && isNegatedBefore(s, zp.start())) continue;
            if (zp.group("pct") != null) {
                BigDecimal n = new BigDecimal(zp.group("pct"));
                int shift = "%".equals(zp.group("sym")) ? 2 : "‰".equals(zp.group("sym")) ? 3 : 4;
                if (n.signum() > 0) out.add(new Quantity(Kind.PROPORTION, "RATIO", n.movePointLeft(shift), zp.group().strip()));
            } else if (zp.group("denom") != null) {
                BigDecimal n = parseCnOrArabicDecimal(zp.group("fnum"));
                int shift = "百".equals(zp.group("denom")) ? 2 : "千".equals(zp.group("denom")) ? 3 : 4;
                if (n != null && n.signum() > 0) out.add(new Quantity(Kind.PROPORTION, "RATIO", n.movePointLeft(shift), zp.group().strip()));
            } else if (zp.group("fracd") != null) {
                Long d = ChineseNumerals.parse(zp.group("fracd")), n = ChineseNumerals.parse(zp.group("fracn"));
                if (d != null && n != null && d > 0 && n > 0 && n < d) {
                    out.add(new Quantity(Kind.PROPORTION, "FRAC:" + n + "/" + d, BigDecimal.ONE, zp.group().strip()));
                }
            } else if (zp.group("mnum") != null) {
                BigDecimal m = parseCnOrArabicDecimal(zp.group("mnum"));
                if (m != null && m.compareTo(BigDecimal.ONE) > 0) {
                    out.add(new Quantity(Kind.PROPORTION, "MULT", m, zp.group().strip()));
                }
            }
        }

        // 4. 英文比例与倍数
        Matcher ep = EN_PROPORTION.matcher(s);
        while (ep.find()) {
            if (skipNegated && isNegatedBefore(s, ep.start())) continue;
            if (ep.group("pct") != null) {
                BigDecimal n = new BigDecimal(ep.group("pct"));
                if (n.signum() > 0) out.add(new Quantity(Kind.PROPORTION, "RATIO", n.movePointLeft(2), ep.group().strip()));
            } else if (ep.group("mnum") != null) {
                BigDecimal m = parseEnNumber(ep.group("mnum"));
                if (m != null && m.compareTo(BigDecimal.ONE) > 0) {
                    out.add(new Quantity(Kind.PROPORTION, "MULT", m, ep.group().strip()));
                }
            }
        }

        // 5. 金额
        Matcher za = ZH_AMOUNT.matcher(s);
        while (za.find()) {
            if (skipNegated && isNegatedBefore(s, za.start())) continue;
            BigDecimal n = parseCnOrArabicDecimal(za.group("num").replace(",", ""));
            if (n == null || n.signum() <= 0) continue;
            BigDecimal mult = "亿元".equals(za.group("unit")) ? BigDecimal.valueOf(100_000_000L)
                    : "万元".equals(za.group("unit")) ? BigDecimal.valueOf(10_000L) : BigDecimal.ONE;
            out.add(new Quantity(Kind.AMOUNT, "CNY", n.multiply(mult), za.group().strip()));
        }
        Matcher ea = EN_AMOUNT.matcher(s);
        while (ea.find()) {
            if (skipNegated && isNegatedBefore(s, ea.start())) continue;
            BigDecimal n = new BigDecimal(ea.group("num").replace(",", ""));
            if (n.signum() <= 0) continue;
            String scale = ea.group("scale") == null ? "" : ea.group("scale").toLowerCase(Locale.ROOT);
            BigDecimal mult = "million".equals(scale) ? BigDecimal.valueOf(1_000_000L)
                    : "thousand".equals(scale) ? BigDecimal.valueOf(1_000L) : BigDecimal.ONE;
            out.add(new Quantity(Kind.AMOUNT, "CNY", n.multiply(mult), ea.group().strip()));
        }
        return out;
    }

    private static boolean isNegatedBefore(String s, int pos) {
        String before = s.substring(Math.max(0, pos - 16), pos);
        return NEGATED_QUANTITY_BEFORE.matcher(before).find();
    }

    private static boolean sameDuration(Quantity a, Quantity b) {
        if ("YEAR".equals(a.unitTag()) && "MONTH".equals(b.unitTag())) {
            return a.value().multiply(BigDecimal.valueOf(12)).compareTo(b.value()) == 0;
        }
        if ("MONTH".equals(a.unitTag()) && "YEAR".equals(b.unitTag())) {
            return b.value().multiply(BigDecimal.valueOf(12)).compareTo(a.value()) == 0;
        }
        if ("WEEK".equals(a.unitTag()) && "DAY".equals(b.unitTag())) {
            return a.value().multiply(BigDecimal.valueOf(7)).compareTo(b.value()) == 0;
        }
        if ("DAY".equals(a.unitTag()) && "WEEK".equals(b.unitTag())) {
            return b.value().multiply(BigDecimal.valueOf(7)).compareTo(a.value()) == 0;
        }
        if ("DAY".equals(a.unitTag()) && "HOUR".equals(b.unitTag())) {
            return a.value().multiply(BigDecimal.valueOf(24)).compareTo(b.value()) == 0;
        }
        if ("HOUR".equals(a.unitTag()) && "DAY".equals(b.unitTag())) {
            return b.value().multiply(BigDecimal.valueOf(24)).compareTo(a.value()) == 0;
        }
        return false;
    }

    /** 精确分数与小数比例等价（如「五分之一」= 20% = 百分之二十，而「三分之一」≠ 20%）。 */
    private static boolean sameProportion(Quantity a, Quantity b) {
        if (a.unitTag().startsWith("FRAC:") && "RATIO".equals(b.unitTag())) return fracEqualsRatio(a.unitTag(), b.value());
        if (b.unitTag().startsWith("FRAC:") && "RATIO".equals(a.unitTag())) return fracEqualsRatio(b.unitTag(), a.value());
        return false;
    }

    private static boolean fracEqualsRatio(String fracTag, BigDecimal ratio) {
        String[] parts = fracTag.substring(5).split("/");
        if (parts.length != 2) return false;
        BigDecimal n = new BigDecimal(parts[0]);
        BigDecimal d = new BigDecimal(parts[1]);
        return ratio.multiply(d).compareTo(n) == 0;
    }

    private static List<String> collectSameKindRaws(List<Quantity> sources, Kind kind) {
        Set<String> raws = new LinkedHashSet<>();
        for (Quantity sq : sources) {
            if (sq.kind() == kind) raws.add(sq.raw());
            if (raws.size() >= 3) break;
        }
        return List.copyOf(raws);
    }

    /** 句子切分：引号内的句号/分号不切分，避免把直接引用原话拦腰截断。 */
    private static List<int[]> splitSentencesPreservingQuotes(String s) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        boolean inCnDouble = false, inCorner = false, inAsciiDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '“') inCnDouble = true;
            else if (c == '”') inCnDouble = false;
            else if (c == '「' || c == '『') inCorner = true;
            else if (c == '」' || c == '』') inCorner = false;
            else if (c == '"') inAsciiDouble = !inAsciiDouble;

            if (c == '\n') {
                inCnDouble = false; inCorner = false; inAsciiDouble = false;
                if (i > start) out.add(new int[]{start, i});
                start = i + 1;
                continue;
            }
            if (inCnDouble || inCorner || inAsciiDouble) continue;
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?'
                    || (c == '.' && (i + 1 == s.length() || Character.isWhitespace(s.charAt(i + 1))) && !isAbbreviationDot(s, i))) {
                out.add(new int[]{start, i + 1});
                start = i + 1;
            }
        }
        if (start < s.length()) out.add(new int[]{start, s.length()});
        return out;
    }

    private static boolean isAbbreviationDot(String s, int dotIdx) {
        int from = Math.max(0, dotIdx - 4);
        String before = s.substring(from, dotIdx).toLowerCase(Locale.ROOT);
        return before.endsWith("art") || before.endsWith("sec") || before.endsWith("no") || before.endsWith("p.a");
    }

    private static String maskSpans(String sentence, List<int[]> quoteRanges, List<CitedRef> cites) {
        char[] chars = sentence.toCharArray();
        for (int[] r : quoteRanges) {
            for (int i = Math.max(0, r[0]); i < Math.min(chars.length, r[1]); i++) chars[i] = ' ';
        }
        for (CitedRef c : cites) {
            for (int i = Math.max(0, c.start()); i < Math.min(chars.length, c.end()); i++) chars[i] = ' ';
        }
        return new String(chars);
    }

    private static List<int[]> clauseSpans(String s) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '，' || c == '；' || c == ';' || (c == ',' && (i + 1 >= s.length() || !Character.isDigit(s.charAt(i + 1))))) {
                if (i > start) out.add(new int[]{start, i});
                start = i + 1;
            }
        }
        if (start < s.length()) out.add(new int[]{start, s.length()});
        return out;
    }

    private static CitedRef nearestPrecedingOrFirst(List<CitedRef> cites, int pos) {
        CitedRef best = cites.get(0);
        for (CitedRef c : cites) {
            if (c.start() <= pos) best = c;
        }
        return best;
    }

    private record ParsedArgs(ArticleKey key, String editionYear) {}

    private static ParsedArgs parseGetLawArticleArgs(String argsJson, String output) {
        if (argsJson == null || argsJson.isBlank()) return null;
        try {
            var obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String title = obj.getStr("title", "").replaceAll("[《》]", "").strip();
            String num = normalizeArticleNumber(obj.getStr("number", ""));
            if (title.isEmpty() || num == null) return null;
            String year = extractEditionYear(title);
            if (year == null && output != null) {
                int nl = output.indexOf('\n');
                year = extractEditionYear(nl > 0 ? output.substring(0, nl) : output);
            }
            return new ParsedArgs(new ArticleKey(LegalSourceCheck.norm(title), num), year);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String extractEditionYear(String text) {
        if (text == null) return null;
        Matcher m = EDITION_YEAR.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String extractEditionYearNear(String s, int start, int end) {
        Matcher old = OLD_EDITION_BEFORE.matcher(s.substring(Math.max(0, start - 12), start));
        if (old.find()) return old.group("year") != null ? old.group("year") : "old";
        String window = s.substring(Math.max(0, start - 16), Math.min(s.length(), end + 16));
        return extractEditionYear(window);
    }

    private static String stripMetadata(String output) {
        return METADATA_LINE.matcher(output).replaceAll("").strip();
    }

    private static String normalizeArticleNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = LegalSourceCheck.plain(raw).strip().replaceAll("^第|条$", "").replaceAll("\\s+", "");
        if (cleaned.isEmpty()) return null;
        String[] parts = cleaned.split("[之\\-]", 2);
        return normalizeNumberParts(parts[0], parts.length > 1 ? parts[1] : null);
    }

    private static String normalizeNumberParts(String art, String sub) {
        Long n = ChineseNumerals.parse(art);
        if (n == null || n < 1 || n > 9999) return null;
        if (sub != null && !sub.isBlank()) {
            Long s = ChineseNumerals.parse(sub);
            if (s != null && s > 0 && s < n) return n + "." + s;
        }
        return String.valueOf(n);
    }

    private static BigDecimal parseCnOrArabicDecimal(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = LegalSourceCheck.plain(raw).strip();
        if (t.matches("\\d+(?:\\.\\d+)?")) return new BigDecimal(t);
        String[] parts = t.split("点", 2);
        Long whole = ("零".equals(parts[0]) || "〇".equals(parts[0])) ? Long.valueOf(0L) : ChineseNumerals.parse(parts[0]);
        if (whole == null) return null;
        if (parts.length == 1) return BigDecimal.valueOf(whole);
        StringBuilder b = new StringBuilder(whole.toString()).append('.');
        for (char c : parts[1].toCharArray()) {
            int d = c == '〇' ? 0 : "零一二三四五六七八九".indexOf(c);
            if (d < 0) return null;
            b.append(d);
        }
        return new BigDecimal(b.toString());
    }

    private static BigDecimal parseEnNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String lower = raw.strip().toLowerCase(Locale.ROOT);
        Integer word = EN_NUMBERS.get(lower);
        if (word != null) return BigDecimal.valueOf(word);
        if (lower.matches("\\d+(?:\\.\\d+)?")) return new BigDecimal(lower);
        return null;
    }
}

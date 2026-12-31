// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.cn.ChineseNumerals;
import com.checkba.service.legal.cn.LawAliases;
import com.checkba.service.legal.cn.LawCitation;
import com.checkba.util.ZhHantConverter;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回答里的法条、利率、LPR 倍数有没有出处（dev-board#2969），纯函数：找出来（{@link #find}）、把材料里写着的记下来
 * （{@link #collect}）、对一对（{@link #known}）、点出来（{@link #named}）。只提醒，不改模型写的字；认不准的一律不说。
 * 合同条款、答辩状段落、预付款与损失的比例都不算。正则没有无界的空隙；找的时候一次最多看 {@link #MAX_TEXT} 字。
 */
public final class LegalSourceCheck {
    private LegalSourceCheck() {}

    /**
     * 要核对的一处。法条：article 是条号（「585」「133.1」= 第133条之一，不是法条时为 null），law 是归一后的法名（裸条号为 null）；利率：value 是小数（24% → 0.24）；
     * LPR 倍数：lpr 为真，value 是倍数。slack：写法本身的舍入余地。written：回答里的写法。
     */
    public record Item(String law, String article, boolean lpr, BigDecimal value, BigDecimal slack, String written) {
        String key() {
            return article != null ? "a" + article : (lpr ? "l" : "r") + value.stripTrailingZeros().toPlainString();
        }
    }

    /**
     * 一份材料里写着的。cites：「法名#条号」；laws / articles：提到过的法名与条号；ranges：连续条文，留着首尾、不展开；authority：法律数据库的结果、官方法律网页、
     * 法律全文——这些里法名与条号分开写也算。
     */
    public record Doc(Set<String> cites, Set<String> laws, Set<String> articles, Set<Range> ranges, Set<BigDecimal> rates, Set<BigDecimal> lpr, boolean authority) {
        /** 去掉助理自己写进这份文件的那几处；别处还带着法名写着的条号留下。 */
        Doc without(Collection<Doc> own) {
            if (own == null || own.isEmpty()) return this;
            Doc left = new Doc(new HashSet<>(cites), laws, new HashSet<>(articles), new HashSet<>(ranges), new HashSet<>(rates), new HashSet<>(lpr), authority);
            for (Doc o : own) {
                left.cites.removeAll(o.cites);
                left.articles.removeAll(o.articles);
                left.ranges.removeAll(o.ranges);
                left.rates.removeAll(o.rates);
                left.lpr.removeAll(o.lpr);
            }
            left.cites.forEach(c -> left.articles.add(c.substring(c.lastIndexOf('#') + 1)));
            return left;
        }

        public boolean empty() {
            return articles.isEmpty() && ranges.isEmpty() && rates.isEmpty() && lpr.isEmpty();
        }

        int size() {
            return cites.size() + laws.size() + articles.size() + ranges.size() + rates.size() + lpr.size();
        }
    }

    /** 「第584条至第586条」；law 是归一后的法名，没写为 null。 */
    record Range(String law, int from, int to) {
        boolean covers(String article) {
            int n = new BigDecimal(article).intValue();
            return n >= from && n <= to;
        }
    }

    /** 一个对话的账：given 给过模型的材料；own 助理本对话里写进各份文件的；written 整份是助理写的文件。 */
    public record Basis(Collection<Doc> given, Map<Long, Set<Doc>> own, Set<Long> written) {
        public Basis(Collection<Doc> given) {
            this(given, Map.of(), Set.of());
        }
    }

    static final int MAX_TEXT = 200_000;
    private static final int CHUNK = 20_000, OVERLAP = 200;
    /** 律师的话超过这么长才当成贴进来的材料：短短一句里点到的法条不是出处。 */
    static final int PASTED = 500;
    /** 裸条号从这个数起才当法条：合同很少有一百条。 */
    private static final int STATUTE_SIZED = 100;

    private static final String NUM = "[0-9零〇一二三四五六七八九十百千两壹贰叁肆伍陆柒捌玖拾佰仟]{1,12}";

    // ---- 法条 ----

    /** 「第585条」「第133条之一」；「第585条之一般规则」不是之一。 */
    private static final String ART = "第\\s?(?<art>" + NUM + ")\\s?条(?:\\s?之\\s?(?<sub>[0-9一二三四五六七八九十]{1,3})(?![般些切定种个]))?";

    private static final Pattern IN_PART = Pattern.compile(
            "《?(?:中华人民共和国)?民法典》?\\s?(?:总则|物权|合同|人格权|婚姻家庭|继承|侵权责任)编(?:通则|分则)?\\s?" + ART);
    /** 「解释第65条」「民法典合同编通则解释第六十五条」「《……解释（一）》第3条」；「定义与解释第1条」是合同标题。 */
    private static final Pattern INTERPRETATION = Pattern.compile(
            "(?<name>(?:《[^《》\\n]{0,58}?|《?(?:民法典》?)?(?:合同编(?:通则)?|担保制度|总则编|物权编|婚姻家庭编|继承编|侵权责任编|时间效力|民间借贷|买卖合同|"
                    + "建设工程(?:施工合同)?|劳动争议|公司法|民事诉讼法|民诉法?|民法典》?)?)(?:司法解释|(?<!定义[与和及])解释)(?:\\s?[(（][一二三四五六][)）])?》?|民间借贷(?:司法)?规定)"
                    + "\\s?的?\\s?" + ART);
    private static final Pattern ANY_ARTICLE = Pattern.compile(ART);
    /** 「第584条至第586条」「第584-586条」：只在材料里认，中间的条文也算写着。 */
    private static final Pattern RANGE = Pattern.compile("第\\s?(?<art>" + NUM + ")\\s?条?\\s?(?:至|到|[-~—–～]{1,2})\\s?第?\\s?(?<to>[万萬0-9零〇一二三四五六七八九十百千两壹贰叁肆伍陆柒捌玖拾佰仟]{1,20})\\s?条");
    /** 裸条号前面紧挨着合同、诉状或别的文件名（可隔着并列的条号）：是那份文件的条款。 */
    private static final Pattern NOT_A_LAW_BEFORE = Pattern.compile(
            "(?:[》〉]|合同|协议|协议书|章程|条款|租约|约定|附件|清单|诉状|答辩状|申请书|判决书|[Aa]greement)(?:\\s?[(（][^()（）\\n]{0,30}[)）])?[”\"\\s]{0,3}[中的之]?\\s?"
                    + "(?:第\\s?" + NUM + "\\s?[条款项]\\s?[、，,和及与至到—~-]{0,2}\\s?){0,8}$");

    private static final String EN_NO = "(?<art>\\d{1,4})[A-Za-z]?(?:-(?<sub>\\d{1,4}))?(?:\\([^()\\n]{1,8}\\)){0,4}";
    private static final String EN_REF = "(?:[Aa]rticles?|ARTICLES?|[Aa]rts?\\.|[Ss]ections?|SECTIONS?|[Ss]ecs?\\.|§{1,2})\\s?";
    private static final String EN_LAW = "(?:(?=[A-Z])(?!(?:Under|The|In|Per|See|Pursuant|According|By|If|As|And|For|To)\\b)(?:(?:[A-Z][\\w.'’&-]{0,30}|of|on|and|for|the|to|in)\\s){1,12}?"
            + "(?:Act|Code|Law|Ordinance|Statute|Regulations?|Directive|Convention|Interpretation|Constitution)\\b(?!\\sof\\s(?:Conduct|Ethics|Practice))|GDPR\\b|PIPL\\b|CISG\\b|UCC\\b)";
    private static final Pattern EN_ARTICLE_OF = Pattern.compile("(?<![\\w§])" + EN_REF + EN_NO + ",?\\s(?:(?:of|under|in)\\s)?(?:the\\s)?(?<law>" + EN_LAW + ")");
    private static final Pattern EN_LAW_ARTICLE = Pattern.compile("\\b(?<law>" + EN_LAW + ")(?:\\sof\\s(?:the\\s)?(?:PRC|People['’]s\\sRepublic\\sof\\sChina))?(?:\\s\\([^()\\n]{1,40}\\))?,?\\s" + EN_REF + EN_NO
            + "(?!\\s(?:of|in)\\sthe\\s(?:[A-Z]?[\\w-]{1,20}\\s){0,3}(?i:contract|agreement|lease|deed))");
    private static final Pattern EN_ANY_ARTICLE = Pattern.compile("(?<![\\w§])" + EN_REF + EN_NO);
    private static final Pattern EN_RANGE = Pattern.compile("(?<![\\w§])" + EN_REF + "(?<art>\\d{1,4})\\s?(?:to|through|[-–—])\\s?(?:" + EN_REF + ")?(?<to>\\d{1,20})\\b(?:,?\\s(?:(?:of|under|in)\\s)?(?:the\\s)?(?<law>" + EN_LAW + "))?");
    private static final Pattern EN_ANY_LAW = Pattern.compile("\\b" + EN_LAW);
    private static final Pattern EN_NOT_A_LAW = Pattern.compile(
            "\\b(?:Agreement|Lease|Deed|Contract(?!\\sLaw)|Statement|Defen[cs]e|(?:Governing|Applicable|Case|Common)\\sLaw)\\b");
    /** 英文法名 → 中文规范简称；长的在前。 */
    private static final Map<String, String> EN_NAMES = new LinkedHashMap<>();
    static {
        String[] pairs = {"civil procedure law", "民事诉讼法", "criminal procedure law", "刑事诉讼法", "administrative procedure law", "行政诉讼法",
                "administrative litigation law", "行政诉讼法", "labor contract law", "劳动合同法", "labour contract law", "劳动合同法", "civil code", "民法典",
                "contract law", "合同法", "company law", "公司法", "labor law", "劳动法", "labour law", "劳动法", "arbitration law", "仲裁法", "criminal law", "刑法",
                "securities law", "证券法", "patent law", "专利法", "trademark law", "商标法", "copyright law", "著作权法", "bankruptcy law", "企业破产法",
                "partnership enterprise law", "合伙企业法", "foreign investment law", "外商投资法", "personal information protection law", "个人信息保护法",
                "pipl", "个人信息保护法", "data security law", "数据安全法", "cybersecurity law", "网络安全法", "anti-monopoly law", "反垄断法"};
        for (int i = 0; i < pairs.length; i += 2) EN_NAMES.put(pairs[i], pairs[i + 1]);
    }

    // ---- 利率 ----

    private static final Pattern PERCENT = Pattern.compile("(?<![\\d.,])(\\d{1,6}(?:\\.\\d{1,8})?)\\s?(%|‰|‱|per\\s?cent\\b)");
    private static final Pattern FRACTION = Pattern.compile(
            "([百千万])分之\\s?(\\d{1,4}(?:\\.\\d{1,6})?|[零〇一二两三四五六七八九十百壹贰叁肆伍陆柒捌玖拾]{1,8}(?:点[零〇一二三四五六七八九]{1,8})?)");
    private static final Pattern INTEREST = Pattern.compile(
            "利率|年化|年息|月息|日息|利息|罚息|年利|月利|日利|资金占用|贷款市场报价|(?i:LPR|per\\s+annum|\\bAPR\\b|annuali[sz]ed|\\bp\\.\\s?a\\b"
                    + "|(?<!\\b(?:equity|ownership|membership|shareholding|controlling|partnership|security|beneficial|minority|majority)\\s)\\binterest\\b(?!s?\\sin\\b))");
    private static final Pattern NOT_INTEREST = Pattern.compile("增长|收益|回报|通胀|税率|(?i:growth|yield|return\\son|inflation|tax\\srate|\\b(?:hold|own|acquir|retain)\\w*\\b)");
    private static final Pattern SHARE_BEFORE = Pattern.compile("(?:损失|总价|价款|货款|预付款|定金|股权|股份|份额|比例)的?\\s?(?:约为|约|不超过|超过|高于|达到|达|为|上限)?\\s?$");
    /** 「0.3% of the unpaid amount」是利率；后面点明是损失、价款、股权的才是比例。 */
    private static final Pattern SHARE_AFTER = Pattern.compile(
            "^\\s?(?:的?(?:预付款|定金|首付|货款|价款|款项|股权|股份|份额|损失|折扣)|(?i:equity|stake|discount|deposit|prepayment"
                    + "|of\\s(?:(?:the|its|total|actual)\\s){0,3}(?:loss|losses|damages|price|purchase|contract|shares|equity))\\b)");
    private static final Pattern RATE_NAME = Pattern.compile("(?:年利率|月利率|日利率|利率|年化|年息|月息|日息)(?:约为|约|为|达|是)?\\s?$");
    private static final Pattern PER_PERIOD = Pattern.compile("(?:[日天月年]|逾期|(?i:per\\s|daily|day|month|annual))[^，,。；;\\n]{0,8}$");
    private static final Pattern PER_PERIOD_AFTER = Pattern.compile(
            "^\\s?(?:(?:/|每)\\s?[日天月年]|(?i:(?:/|per\\s|a\\s|each\\s)\\s?(?:day|month|year|annum)|daily|monthly))");
    private static final Pattern ONLY_A_LEAD = Pattern.compile("(?i)\\s*(?:约为|约|即|合|折合|每年|每日|每月|about|approx\\.?|approximately|i\\.e\\.)?\\s*");
    private static final Pattern ABOUT = Pattern.compile("(?:约|大约|左右|将近|接近|(?i:about|around|approx\\.?|approximately|roughly))[^\\d，,。；;]{0,4}$");
    /** 表格里「年利率（%） 24」「利率 | 0.24」这类没带百分号的数，只在材料里认。 */
    private static final Pattern UNMARKED_RATE = Pattern.compile("(?:利率|年化|年息|月息|日息|(?i:\\brate))[^\\d\\n]{0,12}(\\d{1,3}(?:\\.\\d{1,6})?)(?![\\d.]|\\s?[%‰])");
    private static final Pattern DECIMAL = Pattern.compile("(?<![\\d.,])0\\.\\d{1,8}(?![\\d.])");
    private static final int[] PERIODS = {365, 360, 366, 12, 30};

    // ---- LPR 倍数 ----

    private static final String LPR = "(?:一年期|1年期|同期)?(?:LPR|贷款市场报价利率|贷款基础利率|(?i:loan\\sprime\\srate))";
    private static final String TIMES = "(?:\\d{1,2}(?:\\.\\d{1,2})?\\s?倍?\\s?[-~—–至到]\\s?)?(\\d{1,2}(?:\\.\\d{1,2})?|[一二两三四五六七八九十](?:点[一二三四五六七八九])?)\\s?倍";
    private static final List<Pattern> LPR_TIMES = List.of(
            Pattern.compile(LPR + "[^，,。；;\\n\\dL一二两三四五六七八九十]{0,10}" + TIMES),
            Pattern.compile(TIMES + "\\s?的?\\s?" + LPR),
            Pattern.compile(LPR + "\\s?[×xX]\\s?(\\d(?:\\.\\d{1,2})?)"),
            Pattern.compile("(?i)\\b(\\d(?:\\.\\d{1,2})?|two|three|four|five)[\\s-]?(?:times|x|×)\\s(?:the\\s)?(?:[\\w-]{1,15}\\s){0,4}?(?:LPR|loan\\sprime\\srate)"));
    private static final Pattern LPR_PLUS = Pattern.compile(LPR + "[^，,。；;\\n\\d]{0,8}(?:加计|上浮|加收|上加)\\s?(\\d{1,3}(?:\\.\\d{1,2})?)\\s?%");
    private static final Pattern LPR_PERCENT = Pattern.compile(LPR + "\\s?的\\s?(\\d{2,3}(?:\\.\\d{1,2})?)\\s?%");
    private static final Map<String, Integer> EN_TIMES = Map.of("two", 2, "three", 3, "four", 4, "five", 5);

    // ---- 模型自己标了未核实 ----

    private static final Pattern MARKED = Pattern.compile(LawSourceDownPolicy.UNVERIFIED_MARK.pattern() + "|(?:未经|未|待)核对|(?i)unconfirmed|not\\s+checked");
    private static final Pattern ALL_OF_THEM = Pattern.compile(
            "(?:以上|上述|本文|文中|前述|所引|所列|引用的|涉及的)[^。\\n]{0,16}(?:法条|条文|法律|法规|利率)|"
                    + "(?i)\\b(?:all|the|these|above)\\s(?:[\\w-]{1,15}\\s){0,4}?(?:provisions|articles|statutes|citations|authorities|rates)\\b");
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？!?\\n]|(?<!\\b(?:[Aa]rt|[Ss]ec|p\\.a|No))\\.(?=\\s)");

    /** 我们自己的那句提醒（{@code AssignmentTexts.legalSourceNotice}；繁体已换成简体），模型会照抄进回答：里面点着的不是要核对的内容。 */
    private static final Pattern OWN_NOTICE = Pattern.compile("(?:未核实：下列法条或利率在能读到的文件|Not verified: no source was found in the files that could be read|请核对条文内容：回答中以下内容与本轮查到的条文|請核對條文內容：回答中以下內容與本輪查到的條文|Please check the statute text: the following details in the answer do not match)[^\\n]*");

    /** 文字里要核对的法条、利率和 LPR 倍数，按出现顺序；模型自己标了未核实的、合同条款、款项比例都不在内。 */
    public static List<Item> find(String text) {
        if (text == null || text.isBlank()) return List.of();
        String original = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
        original = original.replace("*", "").replace("`", "");
        String s = plain(original);
        List<Hit> hits = articles(s, true);
        List<Hit> multiples = multiples(s);
        hits.addAll(multiples);
        List<Hit> others = new ArrayList<>();
        List<Hit> rates = new ArrayList<>();
        for (Hit r : rates(s)) {
            if (multiples.stream().anyMatch(m -> r.start < m.end && r.end > m.start)) continue;
            if (isInterest(s, r)) rates.add(r);
            else if (isPeriodic(s, r)) others.add(r);
        }
        // 「每日千分之三（年化约109.5%）」：年化是同一段话里那个日率折出来的，不是凭空来的
        for (Hit r : rates) if (others.stream().noneMatch(o -> sameRate(r.value, slack(s, r), o.value))) hits.add(r);

        Set<String> marked = new HashSet<>();
        List<Item> found = new ArrayList<>();
        hits.sort(java.util.Comparator.comparingInt(h -> h.start));
        List<int[]> sentences = sentences(s);
        List<int[]> notices = new ArrayList<>();
        StringBuilder noticed = new StringBuilder();
        for (Matcher n = OWN_NOTICE.matcher(s); n.find(); ) {
            if (n.group().matches(".*(?:等）|and others\\))\\s*")) return List.of();   // 没有全点出来，说不准剩下的是不是新的
            notices.add(new int[]{n.start(), n.end()});
            noticed.append(original, n.start(), n.end()).append('\n');
        }
        for (int[] part : sentences) {
            if (within(notices, part[0])) continue;
            String sentence = s.substring(part[0], part[1]);
            if (MARKED.matcher(sentence).find() && ALL_OF_THEM.matcher(sentence).find()) return List.of();
        }
        for (Hit h : hits) {
            int start = h.start;
            if (h.value != null && !h.lpr) {
                Matcher name = RATE_NAME.matcher(s.substring(Math.max(0, start - 8), start));
                if (name.find()) start = Math.max(0, start - 8) + name.start();
            }
            String written = original.substring(start, h.end).strip().replaceAll("\\s+", " ");
            if (h.lead != null) written = h.lead + written;
            Item item = new Item(h.law, h.article, h.lpr, h.value, h.value == null || h.lpr ? null : slack(s, h), written);
            int[] in = sentences.stream().filter(p -> h.start >= p[0] && h.start < p[1]).findFirst().orElse(new int[]{h.start, h.end});
            String sent = s.substring(in[0], in[1]);
            boolean selfVerified = LawSourceDownPolicy.claimsVerified(sent);
            // 「……第585条。（未核实）」：紧跟在句号后面的括号也算这一句；同一句既写「经核实」又写「其他条文未核实」时不算已标
            Matcher after = Pattern.compile("^.?\\s?[(（][^()（）\\n]{1,40}[)）]").matcher(s.substring(in[1], Math.min(s.length(), in[1] + 45)));
            // 一句引了几条时，「前者未核实」只管前一条（#3050 第五轮 B6）
            boolean sentMarked;
            int groupCount = 1, which = 0;
            if (h.article != null) {
                List<String> arts = new ArrayList<>();
                List<List<Integer>> groups = new ArrayList<>();
                for (Hit o : hits) {
                    if (o.article == null || o.start < in[0] || o.start >= in[1]) continue;
                    int g = arts.indexOf(o.article);
                    if (g < 0) { arts.add(o.article); groups.add(new ArrayList<>()); g = arts.size() - 1; }
                    groups.get(g).add(o.start);
                }
                groupCount = groups.size();
                which = arts.indexOf(h.article);
                sentMarked = LawSourceDownPolicy.markCovers(s, in, groups, which, MARKED);
            } else {
                sentMarked = MARKED.matcher(sent).find();
            }
            // 句后括号里的「前者 / 后者」也只管它指的那条（#3050 第六轮 B4）
            boolean trailMarked = after.find() && MARKED.matcher(after.group()).find()
                    && LawSourceDownPolicy.trailCovers(after.group(), groupCount, which);
            if (within(notices, h.start) || noticed.indexOf(written) >= 0
                    || (!selfVerified && (sentMarked || trailMarked))) marked.add(item.key());
            else found.add(item);
        }
        found.removeIf(i -> marked.contains(i.key()));
        return found;
    }

    private static boolean within(List<int[]> parts, int at) {
        return parts.stream().anyMatch(p -> at >= p[0] && at < p[1]);
    }

    /** 材料里写着的法条、利率和 LPR 倍数；authority：法律数据库的结果或官方法律网页。 */
    public static Doc collect(String text, boolean authority) {
        return collect(text, authority, () -> false);
    }

    /** 一段段地看，每段之前问一次 stop：要停就返回 null，看了一半的不算数。 */
    public static Doc collect(String text, boolean authority, BooleanSupplier stop) {
        Set<String> cites = new HashSet<>(), laws = new HashSet<>();
        Set<String> articles = new HashSet<>();
        Set<Range> ranges = new HashSet<>();
        Set<BigDecimal> rates = new HashSet<>(), lpr = new HashSet<>();
        boolean full = authority;
        if (text != null && !text.isBlank()) {
            String s = plain(text.replace("*", "").replace("`", ""));
            String accepted = com.checkba.service.DocxPendingRevisionText.stripMarkers(s);
            for (String whole : accepted.equals(s) ? List.of(s) : List.of(s, accepted)) for (int from = 0; from < whole.length(); from += CHUNK) {
                if (stop.getAsBoolean()) return null;
                String t = whole.substring(from, Math.min(whole.length(), from + CHUNK + OVERLAP));
                for (Hit h : articles(t, false)) {
                    articles.add(h.article);
                    if (h.law != null) cites.add(h.law + "#" + h.article);
                }
                ranges(t, ranges);
                lawsNamed(t, laws);
                rates(t).forEach(h -> rates.add(h.value));
                Matcher m = UNMARKED_RATE.matcher(t);
                while (m.find()) rates.add(key(new BigDecimal(m.group(1)).movePointLeft(2)));
                m = DECIMAL.matcher(t);
                while (m.find()) rates.add(key(new BigDecimal(m.group())));
                multiples(t).forEach(h -> lpr.add(h.value));
            }
            full |= !articles.isEmpty() && isStatute(s);
        }
        return new Doc(cites, laws, articles, ranges, rates, lpr, full);
    }

    /** 材料里有没有：given 与 files（案件文件，按文件 ID）里任何一份写着就算；助理自己本对话里写的不算。 */
    public static boolean known(Item item, Basis basis, Map<Long, Doc> files) {
        if (basis == null) return files.values().stream().anyMatch(d -> in(item, d));
        return basis.given().stream().anyMatch(d -> in(item, d)) || files.entrySet().stream().anyMatch(f ->
                !basis.written().contains(f.getKey()) && in(item, f.getValue().without(basis.own().get(f.getKey()))));
    }

    /** 点名用的写法：同一条法条、同一个利率只点一次，照回答里第一次的写法。 */
    public static List<String> named(Collection<Item> items) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Item i : items) {
            String key = i.key() + (i.article() != null ? "#" + i.law() : "");
            // 前面已经带法名点过的条号，后文只写「第585条」的不再点
            if (i.article() != null && i.law() == null && items.stream().anyMatch(o -> i.article().equals(o.article()) && o.law() != null)) continue;
            out.putIfAbsent(key, i.written());
        }
        return List.copyOf(new java.util.LinkedHashSet<>(out.values()));
    }

    /**
     * 律师说的话：利率算出处；法条一律不算——分不出贴进来的是条文原文还是律师自己的概括或主张，
     * 按未核实处理（#3050 第八轮复核 BLOCKING 3；此前长段材料里条号后紧跟条文措辞的算出处）。
     */
    public static Doc fromUser(String text) {
        Doc d = collect(text, false);
        return new Doc(Set.of(), Set.of(), Set.of(), Set.of(), d.rates(), d.lpr(), false);
    }

    // ---- 条文正文（#3050 第六轮 B1）：结果里要有这一条自己的条文措辞，只写条号、摘要、元数据都不算 ----

    private static final Pattern ZH_ARTICLE_NO = Pattern.compile(
            "第\\s*([零〇一二三四五六七八九十百千万两0-9０-９]{1,8})\\s*条(?:\\s*之\\s*([一二三四五六七八九十0-9]{1,3}))?");
    private static final Pattern PROVISION_WORDING = Pattern.compile("应当|不得|可以|有权|的，|者，|(?i)\\b(?:shall|may|must|where)\\b");
    /** 不是条文本身的说法：摘要、转述、元数据、链接。 */
    private static final Pattern NOT_PROVISION = Pattern.compile(
            "摘要|概要|概括|大意|概述|主要内容|规定了|原文|另查|请查阅|该条(?:规定|指出|明确|主要)|本条(?:规定了|主要|讲|是关于|涉及)"
                    + "|施行日期|发布日期|公布日期|生效日期|效力级别|时效性|发布部门|制定机关|https?://|(?i:summar|see\\s+(?:art|sec))");
    private static final Pattern PIECE_END = Pattern.compile("[。；;\\n]");
    private static final Pattern PIECE_LEAD = Pattern.compile("^[\\s　:：，,、“\"「『\\[{]*(?:[（(][^）)\\n]{0,8}[）)])?[\\s　:：，,、“\"「『]*");

    /** 省略号收住的一句是在引出下文，不是条文节选：「关于经济补偿，具体内容如下……」（#3050 第七轮 B1.3）。 */
    private static final Pattern LEAD_IN = Pattern.compile("^(?:关于|有关|对于|涉及)|如下|具体内容|详见|见下");

    /** 一句（到句号、分号或换行）是不是条文措辞；fullStop：这一句以句号或分号收住。 */
    private static boolean provisionPiece(String piece, boolean fullStop) {
        return provisionPiece(piece, fullStop, false);
    }

    /**
     * needWording：这一句只靠句号收住还不够，要有条文措辞。数据库给条文用中文条号；用阿拉伯数字写条号、后面一句话，
     * 多半是摘要或转述（「第585条 损失赔偿范围包括直接损失和可得利益。」，#3050 第七轮 B1.2）。
     */
    private static boolean provisionPiece(String piece, boolean fullStop, boolean needWording) {
        String t = piece.replaceAll("【[^】\\n]{0,30}】|《[^《》\\n]{0,60}》", "");
        t = ZH_ARTICLE_NO.matcher(t).replaceAll("");
        t = PIECE_LEAD.matcher(t).replaceFirst("").strip();
        // 节选到半句、以省略号收住的条文（「每满一年支付一个月工资……」）也算一句：要有逗号分句，标题式的「关于……的规定……」不算
        if (!fullStop && (t.endsWith("…") || t.endsWith("...")) && t.indexOf('，') > 0 && !LEAD_IN.matcher(t).find()) fullStop = true;
        if (needWording) fullStop = false;
        return t.length() >= 8 && (fullStop || PROVISION_WORDING.matcher(t).find()) && !NOT_PROVISION.matcher(t).find()
                && !NOTHING_FOUND.matcher(t).lookingAt() && t.indexOf('？') < 0 && t.indexOf('?') < 0;
    }

    /** 文字里有没有一句是条文措辞。 */
    static boolean holdsProvisionText(String text) {
        if (text == null) return false;
        int from = 0;
        for (Matcher e = PIECE_END.matcher(text); ; ) {
            boolean more = e.find();
            int to = more ? e.start() : text.length();
            if (provisionPiece(text.substring(from, to), more && text.charAt(e.start()) != '\n')) return true;
            if (!more) return false;
            from = e.end();
        }
    }

    /** 条号后面（到下一个条号前）第一句有内容的话是不是条文措辞：「第五百八十五条（现行有效）\n施行日期：…」不是。 */
    private static boolean provisionTextAfterNumber(String after, boolean needWording) {
        int from = 0;
        for (Matcher e = PIECE_END.matcher(after); ; ) {
            boolean more = e.find();
            int to = more ? e.start() : after.length();
            String piece = after.substring(from, to);
            String clean = PIECE_LEAD.matcher(piece.replaceAll("【[^】\\n]{0,30}】|《[^《》\\n]{0,60}》", "")).replaceFirst("").strip();
            if (!clean.isEmpty()) return provisionPiece(piece, more && after.charAt(e.start()) != '\n', needWording);
            if (!more) return false;
            from = e.end();
        }
    }

    /** 结果里带了条文正文的中文条号（主条号）。 */
    static Set<String> articlesWithText(String output) {
        Set<String> out = new HashSet<>();
        if (output == null) return out;
        Matcher m = ZH_ARTICLE_NO.matcher(output);
        List<int[]> spans = new ArrayList<>();
        List<String> numbers = new ArrayList<>();
        while (m.find()) {
            spans.add(new int[]{m.start(), m.end()});
            String half = m.group(1).replace('０', '0').replace('１', '1').replace('２', '2').replace('３', '3').replace('４', '4')
                    .replace('５', '5').replace('６', '6').replace('７', '7').replace('８', '8').replace('９', '9');
            Long n = ChineseNumerals.parse(half);
            numbers.add(n == null ? null : String.valueOf(n));
        }
        for (int i = 0; i < spans.size(); i++) {
            if (numbers.get(i) == null || out.contains(numbers.get(i))) continue;
            int to = i + 1 < spans.size() ? spans.get(i + 1)[0] : output.length();
            boolean arabic = output.substring(spans.get(i)[0], spans.get(i)[1]).matches("第\\s*[0-9０-９]+\\s*条.*");
            if (provisionTextAfterNumber(output.substring(spans.get(i)[1], Math.min(to, spans.get(i)[1] + 300)), arabic)) out.add(numbers.get(i));
        }
        return out;
    }

    /** 只留带了条文正文的条号；结果里没有中文条号（英文判例库等）的照旧。 */
    static Doc onlyWithText(Doc doc, String output) {
        if (doc == null || output == null || !ZH_ARTICLE_NO.matcher(output).find()) return doc;
        Set<String> withText = articlesWithText(output);
        java.util.function.Predicate<String> keep = a -> withText.contains(a.contains(".") ? a.substring(0, a.indexOf('.')) : a);
        Set<String> cites = new HashSet<>();
        for (String c : doc.cites()) if (keep.test(c.substring(c.lastIndexOf('#') + 1))) cites.add(c);
        Set<String> articles = new HashSet<>();
        for (String a : doc.articles()) if (keep.test(a)) articles.add(a);
        Set<Range> ranges = new HashSet<>();
        for (Range r : doc.ranges()) if (withText.contains(String.valueOf(r.from())) && withText.contains(String.valueOf(r.to()))) ranges.add(r);
        return new Doc(cites, doc.laws(), articles, ranges, doc.rates(), doc.lpr(), doc.authority());
    }

    /** 官方法律网页：只认带了条文正文的条号，网页只列条号、目录的不算（#3050 第六轮 B1）。 */
    public static Doc fromOfficialPage(String output) {
        return onlyWithText(collect(output, true), output);
    }

    /**
     * 单条查询：所查的那一条自己（条号后面到下一个条号前）有没有条文措辞——查第584条回来「第五百八十四条」
     * 加第五百八十五条的正文不算查到（#3050 第七轮 B1.1）。结果里没有中文条号、或参数里的条号读不出来时看整段。
     */
    static boolean requestedArticleHasText(String argsJson, String output) {
        Long n = null;
        try {
            String number = cn.hutool.json.JSONUtil.parseObj(argsJson).getStr("number", "").strip()
                    .replaceAll("^第\\s*|\\s*条.*$", "").replaceAll("(?:之|\\.).*$", "");   // 「133.1」看第133条那一块
            n = ChineseNumerals.parse(number);
        } catch (RuntimeException e) {
            // 参数读不出来：看整段
        }
        if (n == null || output == null) return holdsProvisionText(output);
        // 结果按条排（行首就是条号）时只看所查那一条自己的一块；条号只是句中顺带提到的（判决摘录等），照旧看整段
        Set<String> headed = new HashSet<>();
        for (Matcher h = ARTICLE_LINE.matcher(output); h.find(); ) {
            Long k = ChineseNumerals.parse(fullWidthDigits(h.group(1)));
            if (k != null) headed.add(String.valueOf(k));
        }
        // 没有行首条号：别的条号后面那一段不算，只看剩下的——查第584条回来「第五百八十四条，另见第五百八十五条 …」
        // 借不到第585条的正文（#3050 第八轮 B1）
        if (headed.isEmpty()) return holdsProvisionText(withoutOtherArticles(output, String.valueOf(n)));
        return headed.contains(String.valueOf(n)) && articlesWithText(output).contains(String.valueOf(n));
    }

    /** 去掉别的条号起、到下一个条号前的那几段；所查的条号与条号前的文字留着。 */
    private static String withoutOtherArticles(String output, String number) {
        StringBuilder kept = new StringBuilder();
        int from = 0;
        boolean skipping = false;
        for (Matcher m = ZH_ARTICLE_NO.matcher(output); m.find(); ) {
            if (!skipping) kept.append(output, from, m.start());
            Long k = ChineseNumerals.parse(fullWidthDigits(m.group(1)));
            skipping = k == null || !String.valueOf(k).equals(number);
            if (!skipping) kept.append(output, m.start(), m.end());
            else kept.append('\n');
            from = m.end();
        }
        if (!skipping) kept.append(output.substring(from));
        return kept.toString();
    }

    /**
     * 行首（可带【…】抬头、《法名》）的条号。空白只在各自的记号后面、不跨行：三段能跨行的空白挨在一起，空行多时会回退得极慢；
     * 【…】或《…》后面换行再写「第N条」的，那一行自己就以条号开头，照样认得出。
     */
    private static final Pattern ARTICLE_LINE = Pattern.compile(
            "(?m)^[ \\t　]*(?:【[^】\\n]{0,30}】[ \\t　]*)?(?:《[^《》\\n]{0,60}》[ \\t　]*)?第\\s*([零〇一二三四五六七八九十百千万两0-9０-９]{1,8})\\s*条");

    private static String fullWidthDigits(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) b.append(c >= '０' && c <= '９' ? (char) ('0' + (c - '０')) : c);
        return b.toString();
    }

    /** 法律数据库工具的结果；没查到、不可用时返回 null——那时回执里的条号只是把查询词又念了一遍。 */
    public static Doc fromDatabase(String tool, String argsJson, String output) {
        if (output == null || LegalTools.isVendorUnavailable(output) || LegalTools.isPkulawCreditsExhausted(output)) return null;
        String head = output.strip();
        Object json = null;
        if (machineRead(head) || head.matches("\\[\\s*]")) try {
            json = cn.hutool.json.JSONUtil.parse(head);
        } catch (RuntimeException e) {
            // 截断了的 JSON：按正文看
        }
        if (!holdsText(json == null ? head : json)) return null;
        // 单条查询：结果里要有一句条文措辞；只回来一个「第五百八十四条」、施行日期这类的不算查到（#3050 第六轮 B1）
        if ("get_law_article".equals(tool) && !requestedArticleHasText(argsJson, output)) return null;
        if ("get_law_article".equals(tool)) try {
            var args = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String title = args.getStr("title", "").replaceAll("[《》]", "").strip();
            String number = args.getStr("number", "").strip().replaceAll("^第|条$", "");
            if (!title.isEmpty() && !number.isEmpty()) {
                // 只把本次实际查到的这一条记成法条出处，不把正文里偶然交叉引用的别条当成已查到（#2881）。
                // 法名取回执里这一条自己的抬头（「《中华人民共和国民法典》第一千零八十二条」，录下的真实回执就这样写），
                // 要与所查的法名对上；没写法名、写的是别的法，都不算出处，不拿请求参数补（#2924 r11 BLOCKING 1）。
                // 所查的法名比不了（英文名没有对应的中文）、条号读不出来：分不清，不算出处（#2924 r12 BLOCKING 1、4）
                String law = norm(title);
                String key = queriedArticleKey(number);
                if (ascii(law) || key == null) return null;
                // 回执里有几条记录时只认法名与条号都对上的那一条，利率、LPR 也只从这一条里取（#2924 r12 BLOCKING 3）
                String record = matchingRecord(law, key, output);
                if (record == null || !requestedArticleHasText(argsJson, record)) return null;
                Doc body = collect(record, true);
                return new Doc(Set.of(law + "#" + key), Set.of(law), Set.of(key), Set.of(), body.rates(), body.lpr(), true);
            }
        } catch (RuntimeException e) {
            // 参数读不出来：只看结果正文
        }
        // 检索类结果（law_search 等）给的是摘要和片段，分不出哪句是条文原文、哪句是转述：条文一律不算出处，
        // 只有单条查询所查那一条自己的正文算；利率、LPR、法名照旧（#3050 第八轮 B2）
        // 例外：法宝检索给的逐条记录（law_title + article_number + article_content 三个字段，内容以同一条号开头、带条文措辞）
        // 是数据库按字段给的条文本身，不是摘要；按字段结构认，不看措辞词表。只认 law_search，law_recognition 是识别回显不算
        Doc all = collect(output, true);
        Doc records = "law_search".equals(tool) && semanticSearch(argsJson) ? fromArticleRecords(output) : null;
        if (records == null) return new Doc(Set.of(), all.laws(), Set.of(), Set.of(), all.rates(), all.lpr(), all.authority());
        // 逐条记录只按「法名#条号」成对认：法名与条号分开记（laws + authority）的话，两条记录（《民法典》第585条、《公司法》第3条）
        // 会让《公司法》第585条也算有出处（#2924 BLOCKING 1 裁定：条号与法名都要对上同一条记录）
        return new Doc(records.cites(), Set.of(), records.articles(), records.ranges(), all.rates(), all.lpr(), false);
    }

    /**
     * 回执里一条记录的抬头「《法名》第N条」「《法名》第N条之一」：在一行开头（可带「1.」「（一）」「一、」这样的序号、【…】），
     * 在 JSON 里一个字段值的开头或 \\n 后面，或整份回执开头一个「查询结果：」这样的短标签之后。
     * 正文中间顺带提到的「参照《民法典》第四十七条」「关联引文："《民法典》第四十七条"」不是抬头（#2924 r12 BLOCKING 1、2）。
     * 抬头前只跳过同一行的空白，不跨行；每段空白跟在各自的记号后面，不会两段挨着回退（#2924 r12 SHOULD 1）。
     */
    private static final Pattern HEADED_LAW_ARTICLE = Pattern.compile(
            "(?m)(?:\\A[\\s　]*[^\\n《》：:。，,；;“”\"]{0,12}[：:][\\s　]*"
                    + "|(?:^|(?<=\"[ \\t]{0,4}:[ \\t]{0,4}\"|[\\[,{][ \\t]{0,4}\")|(?<=\\\\n))[ \\t　]*"
                    + "(?:(?:\\d{1,3}[.、．)）]|[（(][一二三四五六七八九十\\d]{1,3}[)）]|[一二三四五六七八九十]{1,3}[、．.])[ \\t　]*)?"
                    + "(?:【[^】\\n]{0,30}】[ \\t　]*)?)《([^《》\\n]{1,60})》[\\s　]*"
                    + "第\\s*([零〇一二三四五六七八九十百千万两0-9０-９]{1,8})\\s*条(?:\\s*之\\s*([一二三四五六七八九十0-9０-９]{1,3})(?![般些切定种个]))?");

    private static final Pattern QUERIED_NUMBER = Pattern.compile(
            "第?([零〇一二三四五六七八九十百千万两0-9]{1,12})条?(?:(?:之|\\.)([一二三四五六七八九十0-9]{1,3}))?条?");

    /** 请求参数里的条号：「585」「第五百八十五条」→「585」；「133.1」「第133条之一」→「133.1」。读不出来返回 null。 */
    static String queriedArticleKey(String number) {
        if (number == null) return null;
        Matcher m = QUERIED_NUMBER.matcher(fullWidthDigits(number).replaceAll("[\\s　]", ""));
        if (!m.matches()) return null;
        return articleKey(m.group(1), m.group(2));
    }

    /** 主条号与之几拼成「133.1」；之几是 0（「585.0」）当没有；之几不小于主条号、读不出来返回 null。 */
    private static String articleKey(String main, String sub) {
        int n = number(fullWidthDigits(main));
        if (n == 0) return null;
        if (sub == null) return String.valueOf(n);
        String s = fullWidthDigits(sub);
        if (s.matches("0+")) return String.valueOf(n);
        int k = number(s);
        return k > 0 && k < n ? n + "." + k : null;
    }

    /**
     * 单条查询的回执里法名（按 {@link #norm} 归一、{@link #sameLaw} 比较，英文名一概不认）与条号（之几也要一样）都对上的那一条记录：
     * 从它的抬头到下一条记录的抬头。没有这样一条返回 null；别的记录写着同一条号、法名不同的，不影响这一条，也不取它的文字。
     * 这一条前面已有别的法的抬头时也返回 null：分不清它是另一条记录，还是那部法的正文里另起一行引的（#2924 r12 BLOCKING 1）。
     */
    static String matchingRecord(String law, String key, String output) {
        if (law == null || key == null || output == null || ascii(law)) return null;
        int start = -1;
        boolean headed = false;
        for (Matcher m = HEADED_LAW_ARTICLE.matcher(output); m.find(); ) {
            headed = true;
            if (start >= 0) return output.substring(start, m.start());
            String named = norm(m.group(1));
            if (ascii(named) || !sameLaw(law, named)) return null;
            if (key.equals(articleKey(m.group(2), m.group(3)))) start = m.start();
        }
        if (start >= 0) return output.substring(start);
        return headed ? null : matchingEnglishRecord(law, key, output);
    }

    /** 英文记录的抬头：行首「Article 585」「Article 133-1」，可带「of the Civil Code」。 */
    private static final Pattern EN_HEADED_ARTICLE = Pattern.compile(
            "(?m)^[ \\t]*Article[ \\t]+(\\d{1,4})(?:-(\\d{1,3}))?\\b(?:[ \\t]+of[ \\t]+(?:the[ \\t]+)?((?:[A-Z][\\w'-]*[ \\t]+){0,8}?(?:Law|Code|Act)))?");

    /**
     * 回执里没有中文抬头时按英文记录找（#2924 r13）：没写法名的记录算所查那部法的；写了法名的，要换得成中文且是同一部。
     * 这一条前面已有写明别的法的记录时返回 null，同中文。
     */
    private static String matchingEnglishRecord(String law, String key, String output) {
        int start = -1;
        for (Matcher m = EN_HEADED_ARTICLE.matcher(output); m.find(); ) {
            if (start >= 0) return output.substring(start, m.start());
            if (m.group(3) != null) {
                String named = norm(m.group(3));
                if (ascii(named) || !sameLaw(law, named)) return null;
            }
            if (key.equals(articleKey(m.group(1), m.group(2)))) start = m.start();
        }
        return start >= 0 ? output.substring(start) : null;
    }

    /** law_search 的语义检索（缺省）才给逐条记录；关键词检索（mode=keyword）给的是法规列表和片段。参数读不出来不算。 */
    static boolean semanticSearch(String argsJson) {
        return "semantic".equals(lawSearchMode(argsJson));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper ARGS_JSON = new com.fasterxml.jackson.databind.ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 调用参数的紧凑 JSON（一行，没有换行）；不是一个 JSON 对象时返回 null。没给参数是 "{}"。 */
    static String compactArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return "{}";
        try {
            com.fasterxml.jackson.databind.JsonNode args = ARGS_JSON.readTree(argsJson);
            return args != null && args.isObject() ? ARGS_JSON.writeValueAsString(args) : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * law_search 这次调用用的检索方式：参数按 JSON 读（空白、换行、键的先后、大小写、转义写法都不影响），口径同 {@code LegalTools.law_search}：
     * 没给参数、没给 mode、mode 为 null 或空白都是缺省的 semantic；返回 "semantic" / "keyword"。
     * 读不出来（不是一个 JSON 对象、同一个键给了两次、mode 不是字符串、别的取值）返回 null，当作不是语义检索（#3050 第九轮复核 BLOCKING 2）。
     * 判断检索方式只用这一个方法，别处不按文字猜。
     */
    static String lawSearchMode(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return "semantic";
        try {
            com.fasterxml.jackson.databind.JsonNode args = ARGS_JSON.readTree(argsJson);
            if (args == null || !args.isObject()) return null;
            com.fasterxml.jackson.databind.JsonNode mode = args.get("mode");
            if (mode == null || mode.isNull()) return "semantic";
            if (!mode.isTextual()) return null;
            String m = mode.asText().strip().toLowerCase(Locale.ROOT);
            if (m.isEmpty()) return "semantic";
            return "semantic".equals(m) || "keyword".equals(m) ? m : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * 法宝语义检索的逐条记录（#3050 第八轮复核 BLOCKING 1）：整个回执按 JSON 读，只能是一个接一个的对象（或一个对象数组），
     * 中间夹一句别的就整份不认；每个对象自己那一层的 law_title、article_number、article_content 三个字段齐全，
     * 内容开头就是同一条号、后面有条文措辞，才算这一条查到了。不在文字里找字段名。
     * 录下来的回执（pkulaw/2026-11/search_article.raw）几条记录直接拼在一起、每条末尾被截掉：
     * 等着下一个字段名时碰到下一条的「{」或回执结束，算这一条到头了。
     */
    static Doc fromArticleRecords(String output) {
        List<java.util.Map<String, Object>> records = RecordReader.read(output);
        if (records == null) return null;
        StringBuilder cites = new StringBuilder();
        for (var rec : records) {
            if (!(rec.get("law_title") instanceof String rawTitle) || !(rec.get("article_content") instanceof String rawContent)) continue;
            String number = recordNumber(rec.get("article_number"));
            String title = rawTitle.replaceAll("[《》]", "").strip();
            String content = rawContent.strip();
            Matcher head = ZH_ARTICLE_NO.matcher(content);
            if (number == null || title.isEmpty() || title.length() > 120 || !head.lookingAt()) continue;
            Long k = ChineseNumerals.parse(fullWidthDigits(head.group(1)));
            if (k == null || !String.valueOf(k).equals(number) || head.group(2) != null) continue;
            if (!holdsProvisionText(content.substring(head.end()))) continue;
            cites.append('《').append(title).append("》第").append(k).append("条\n");
        }
        return cites.length() == 0 ? null : collect(cites.toString(), true);
    }

    /** "585.0"、"585"、585、585.0 都是第585条；带小数、读不出来的不算。 */
    private static String recordNumber(Object v) {
        String t = v instanceof String str ? str.strip() : v instanceof java.math.BigDecimal || v instanceof Long ? v.toString() : null;
        if (t == null || !t.matches("[0-9]{1,5}(?:\\.0+)?")) return null;
        return String.valueOf(Integer.parseInt(t.replaceAll("\\.0+$", "")));
    }

    /** 只读 JSON 的那几样东西；语法不对返回 null。值是字符串、数字（BigDecimal / Long）、布尔、null，嵌套的对象与数组只校验不留。 */
    private static final class RecordReader {
        private final String s;
        private int i;
        private boolean ended;

        private RecordReader(String s) {
            this.s = s;
        }

        static List<java.util.Map<String, Object>> read(String output) {
            if (output == null) return null;
            RecordReader r = new RecordReader(output.strip());
            try {
                return r.top();
            } catch (IllegalStateException e) {
                return null;
            }
        }

        private List<java.util.Map<String, Object>> top() {
            List<java.util.Map<String, Object>> out = new ArrayList<>();
            ws();
            if (peek() == '[') {
                i++;
                ws();
                if (peek() == ']') return out;
                while (true) {
                    ws();
                    out.add(object());
                    if (ended) return out;
                    ws();
                    if (eof()) return out;
                    char c = s.charAt(i++);
                    if (c == ']') break;
                    if (c != ',') throw bad();
                }
                ws();
                if (!eof()) throw bad();
                return out;
            }
            while (true) {
                ws();
                if (eof()) return out;
                out.add(object());
                if (ended) return out;
                ws();
                if (!eof() && peek() == ',') i++;
            }
        }

        /** 一个对象；被截掉的（等字段名时碰到下一个「{」或结束）也算到头。 */
        private java.util.Map<String, Object> object() {
            if (peek() != '{') throw bad();
            i++;
            java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
            ws();
            if (eof()) { ended = true; return map; }
            if (peek() == '}') { i++; return map; }
            while (true) {
                ws();
                if (eof()) { ended = true; return map; }
                if (peek() == '{') return map;
                String key = string();
                if (ended) return map;
                ws();
                if (eof()) { ended = true; return map; }
                if (s.charAt(i++) != ':') throw bad();
                ws();
                Object v = value();
                if (ended) return map;
                if (!map.containsKey(key)) map.put(key, v);
                ws();
                if (eof()) { ended = true; return map; }
                char c = s.charAt(i++);
                if (c == '}') return map;
                if (c != ',') throw bad();
            }
        }

        private Object value() {
            if (eof()) { ended = true; return null; }
            char c = peek();
            if (c == '"') return string();
            if (c == '{') {
                object();
                return null;
            }
            if (c == '[') {
                i++;
                ws();
                if (!eof() && peek() == ']') { i++; return null; }
                while (true) {
                    ws();
                    value();
                    if (ended) return null;
                    ws();
                    if (eof()) { ended = true; return null; }
                    char d = s.charAt(i++);
                    if (d == ']') return null;
                    if (d != ',') throw bad();
                }
            }
            for (String word : new String[]{"true", "false", "null"}) {
                if (s.startsWith(word, i)) {
                    i += word.length();
                    return "true".equals(word) ? Boolean.TRUE : "false".equals(word) ? Boolean.FALSE : null;
                }
            }
            Matcher m = NUMBER.matcher(s).region(i, s.length());
            if (!m.lookingAt()) throw bad();
            i = m.end();
            String n = m.group();
            return n.matches("-?[0-9]{1,18}") ? (Object) Long.parseLong(n) : new java.math.BigDecimal(n);
        }

        private String string() {
            if (peek() != '"') throw bad();
            i++;
            StringBuilder b = new StringBuilder();
            while (true) {
                if (eof()) { ended = true; return null; }
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c < 0x20) throw bad();
                if (c != '\\') { b.append(c); continue; }
                if (eof()) { ended = true; return null; }
                char e = s.charAt(i++);
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) { ended = true; return null; }
                        String hex = s.substring(i, i + 4);
                        if (!hex.matches("[0-9a-fA-F]{4}")) throw bad();
                        b.append((char) Integer.parseInt(hex, 16));
                        i += 4;
                    }
                    default -> throw bad();
                }
            }
        }

        private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");

        private void ws() {
            while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\n' || s.charAt(i) == '\r' || s.charAt(i) == '\t')) i++;
        }

        private boolean eof() {
            return i >= s.length();
        }

        private char peek() {
            if (eof()) throw bad();
            return s.charAt(i);
        }

        private static IllegalStateException bad() {
            return new IllegalStateException("not JSON");
        }
    }

    private static final Pattern NOTHING_FOUND = Pattern.compile(
            "未找到|没有找到|未检索到|未识别到|未查到|没有查到|未查询到|查无|未命中|无相关|暂无|共返回\\s*0\\s*条|不可用(?!于)|(?i:not\\sfound|no\\s(?:results?|match|records?)|unavailable)|^null$");
    /** 长回执开头（前 160 字）明确写明 0 条结果时也算没查到，不误伤长法条正文里偶然出现的「未找到」。 */
    private static final Pattern ZERO_RESULT_HEADER = Pattern.compile(
            "(?:本次检索)?共(?:返回|检索到|找到)\\s*0\\s*条|(?i)\\b(?:returned|found)\\s+0\\s+(?:results?|cases?|articles?|items?)\\b|\\btotal\\s*[:=]\\s*0\\b");
    /** 查询回执里装正文的字段；一个都没装着东西就是没查到。 */
    private static final Set<String> RESULT_KEYS = Set.of("data", "result", "results", "items", "list", "records", "content", "text");
    /** 不是正文的字段：提示、诊断、把查询词又念了一遍的。 */
    private static final Pattern NOT_THE_TEXT = Pattern.compile("(?i)message|msg|error.*|detail.*|reason|hint|status|code|query|keywords?|request.*|tool");

    /** 查询结果里有没有正文。JSON 按字段看，不看总长；正文很长时，中间出现「未找到」这几个字不算没查到。 */
    private static boolean holdsText(Object v) {
        if (v instanceof cn.hutool.json.JSONArray a) return a.stream().anyMatch(LegalSourceCheck::holdsText);
        if (v instanceof cn.hutool.json.JSONObject o) {
            String error = o.getStr("error", ""), status = o.getStr("status", "").toLowerCase(Locale.ROOT);
            if (!Set.of("", "null", "false", "{}", "[]").contains(error) || "false".equals(o.getStr("success")) || "true".equals(o.getStr("isError"))
                    || Set.of("error", "failed", "failure", "not_found").contains(status)) return false;
            boolean named = RESULT_KEYS.stream().anyMatch(o::containsKey);
            return o.entrySet().stream().anyMatch(e -> (named ? RESULT_KEYS.contains(e.getKey()) : !NOT_THE_TEXT.matcher(e.getKey()).matches()) && holdsText(e.getValue()));
        }
        if (!(v instanceof CharSequence)) return false;
        String t = v.toString().strip();
        return !t.isEmpty() && !t.startsWith("Error") && !t.startsWith("错误")
                && !t.startsWith("法规检索本次不可用")
                && !t.startsWith("Statute lookup is unavailable")
                && !LegalTools.isPkulawCreditsExhausted(t)
                && !(t.length() < 400 ? shortSaysNothing(t) : longSaysNothing(t))
                && !ZERO_RESULT_HEADER.matcher(t.length() < 160 ? t : t.substring(0, 160)).find();
    }

    /**
     * 短回执一般看全文；首行是条文标题（写着「第N条」）时，只看标题和紧跟着的那一句：
     * 标题后面直接说查无（「第9999条\n未找到该条文」「第9999条：未找到」），或紧跟的那一句很短、
     * 或在说没找到条文本身的，算没查到；法条正文里偶然出现的「未找到替代交易对手」不算（dev-board#3050）。
     */
    private static boolean shortSaysNothing(String t) {
        int nl = t.indexOf('\n');
        Matcher h = ARTICLE_HEADING.matcher(t);
        if (!h.find() || (nl >= 0 && h.start() > nl)) return NOTHING_FOUND.matcher(t).find();
        if (NOTHING_FOUND.matcher(t.substring(0, h.end())).find()) return true;
        String rest = HEADING_TAIL.matcher(t.substring(h.end())).replaceFirst("");
        int end = rest.indexOf('\n');
        String next = (end < 0 ? rest : rest.substring(0, end)).strip();
        return NOTHING_FOUND.matcher(rest).lookingAt() || NOTHING_FOUND_ARTICLE.matcher(next).find()
                || (next.length() <= 20 && NOTHING_FOUND.matcher(next).find());
    }

    /**
     * 长回执：看开头；首行是条文标题（160 字内）时，同短回执一样看标题和紧跟着的那一句——
     * 「第9999条\n未找到该条文。」后面再跟一大段检索说明的，仍算没查到（#3050 第五轮 B5）。
     */
    private static boolean longSaysNothing(String t) {
        if (NOTHING_FOUND.matcher(leadOf(t)).find()) return true;
        int nl = t.indexOf('\n');
        if (nl < 0 || nl > 160) return false;
        // 条文标题在第一行，或第一行是供应商抬头、标题在第二行（#3050 第六轮 B3）
        Matcher h = ARTICLE_HEADING.matcher(t);
        if (!h.find() || h.start() > 160) return false;
        int line = t.lastIndexOf('\n', h.start()) + 1;
        // 标题前面只有抬头、空行这类没有条文的几行（160 字内）也算：「【…查询结果】\n\n《民法典》第9999条\n未找到该条文。」（#3050 第七轮 B3）
        return (line == 0 || !holdsProvisionText(t.substring(0, line))) && shortSaysNothing(t.substring(line));
    }

    /** 标题与后文之间的空白、标点。 */
    private static final Pattern HEADING_TAIL = Pattern.compile("^[\\s：:，,。.、\\-—）)》]*");
    /** 说没找到的是条文本身（「未找到对应条文」「没有查到相关法条」）。 */
    private static final Pattern NOTHING_FOUND_ARTICLE = Pattern.compile(
            "(?:未找到|没有找到|未检索到|未查到|没有查到|未查询到|查无)[^，,。；;\\n]{0,8}(?:条文|法条|该条|本条|此条|相关|结果|记录|内容|数据)");

    private static final Pattern ARTICLE_HEADING = Pattern.compile("第\\s*[0-9０-９一二三四五六七八九十百千零〇两]+\\s*条");

    /**
     * 长回执只看开头：前 30 字；首行在 160 字内结束时看整个首行（查无的说法常在首行后半句，dev-board#3050）。
     * 没有换行或首行很长的，多半是条文正文本身，仍只看前 30 字，免得正文里的「未找到」被误判。
     */
    private static String leadOf(String t) {
        int nl = t.indexOf('\n');
        return t.substring(0, nl > 30 && nl <= 160 ? nl : 30);
    }

    /** 北大法宝、CourtListener、名字里写着 law / legal 的外接法律工具。 */
    public static boolean isLegalDatabase(String tool) {
        if (tool == null) return false;
        String t = tool.toLowerCase(Locale.ROOT);
        return LegalTools.pkulawToolNames().contains(tool) || t.startsWith("courtlistener_") || t.contains("pkulaw")
                || t.matches(".*(?:^|[_-])(?:law|laws|legal|statutes?)(?:[_-].*|$)");
    }

    private static final Pattern OFFICIAL_HOST = Pattern.compile(
            "(?:.*\\.)?(?:gov|(?:gov|gob|gouv|govt)\\.[a-z]{2}|go\\.(?:jp|kr|th|id)|gc\\.ca|europa\\.eu|legifrance\\.gouv\\.fr|gesetze-im-internet\\.de"
                    + "|judiciary\\.hk|hkcfa\\.hk|judiciary\\.uk|supremecourt\\.uk|uncitral\\.org|un\\.org|wipo\\.int|icj-cij\\.org|court\\.org\\.cn)");

    /** 网址是不是政府、法院或官方法律库：按解析出来的主机名认，不看字符串里有没有那几个字。 */
    public static boolean officialPage(String url) {
        if (url == null) return false;
        try {
            String u = url.strip();
            var uri = java.net.URI.create(u.contains("://") ? u : "https://" + u);
            String host = uri.getHost();
            return host != null && uri.getScheme().matches("(?i)https?")
                    && OFFICIAL_HOST.matcher(host.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "")).matches();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 写文件的工具参数里，哪些是写进去的字（fresh），哪些是拿来定位的原文（old）；读不出来都是空。 */
    public record WriteArgs(String fresh, String old) {}

    private static final Pattern OLD_KEY = Pattern.compile("(?i)(?:find|search|old|expected|anchor|original|match|target).*");
    private static final Pattern PLAIN_KEY = Pattern.compile("(?i).*(?:ids?|name|path|url|ref|command|mode|style|color|font|profileJson|format)");

    public static WriteArgs writeArgs(String argsJson) {
        StringBuilder fresh = new StringBuilder(), old = new StringBuilder();
        try {
            walk(cn.hutool.json.JSONUtil.parse(argsJson), "", fresh, old, 0);
        } catch (RuntimeException e) {
            return new WriteArgs("", "");
        }
        return new WriteArgs(fresh.toString(), old.toString());
    }

    private static void walk(Object v, String key, StringBuilder fresh, StringBuilder old, int depth) {
        if (v == null || depth > 8) return;
        if (v instanceof cn.hutool.json.JSONObject o) o.forEach((k, x) -> walk(x, k, fresh, old, depth + 1));
        else if (v instanceof cn.hutool.json.JSONArray a) a.forEach(x -> walk(x, key, fresh, old, depth + 1));
        else if (v instanceof CharSequence c) {
            String t = c.toString(), head = t.strip();
            if (PLAIN_KEY.matcher(key).matches()) return;
            if (head.startsWith("{") || head.startsWith("[")) try {   // recordsJson 这类把 JSON 又包成字符串的参数
                walk(cn.hutool.json.JSONUtil.parse(head), key, fresh, old, depth + 1);
                return;
            } catch (RuntimeException e) {
                // 不是 JSON：按正文看
            }
            (OLD_KEY.matcher(key).matches() ? old : fresh).append(t).append('\n');
        }
    }

    /** 整段是给程序读的 JSON，不是给人看的回答。 */
    public static boolean machineRead(String text) {
        String t = text == null ? "" : text.strip().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("```$", "").strip();
        return t.matches("(?s)\\{\\s*[\"}].*\\}|\\[\\s*[\\[{\"].*\\]");
    }

    // ---- 内部 ----

    private static final class Hit {
        final int start, end;
        String law, lead, article;
        boolean lpr;
        BigDecimal value, ulp;

        Hit(int start, int end) {
            this.start = start;
            this.end = end;
        }
    }

    /** strict：只要要核对的（回答）；否则连「第三条」「Article 1」也收（材料）。 */
    private static List<Hit> articles(String s, boolean strict) {
        List<Hit> out = new ArrayList<>();
        if (s.indexOf('条') >= 0) {
            for (LawCitation c : LawCitation.findAll(s)) {
                if (!strict || isLawTitle(c.lawTitle())) {
                    Hit h = article(c.start(), c.end(), norm(c.lawTitle()), c.articleNumber());
                    // 「《民法典》第584条、第585条」里的后一条自己不带法名
                    if (c.raw().startsWith("第")) h.lead = "《" + c.lawTitle() + "》";
                    out.add(h);
                }
            }
            for (Pattern p : List.of(IN_PART, INTERPRETATION)) {
                Matcher m = p.matcher(s);
                while (m.find()) {
                    if (p == INTERPRETATION && strict && asVerb(s, m)) continue;
                    add(out, m, p == IN_PART ? "民法典" : interpretation(m.group("name")));
                }
            }
            Matcher m = ANY_ARTICLE.matcher(s);
            while (m.find()) {
                if (strict && (number(m) < STATUTE_SIZED || NOT_A_LAW_BEFORE.matcher(s.substring(Math.max(0, m.start() - 90), m.start())).find())) continue;
                if (strict) add(out, m, null);
                else if (number(m) > 0) out.add(article(m.start(), m.end(), null, articleNumber(m)));
            }
        }
        for (Pattern p : List.of(EN_ARTICLE_OF, EN_LAW_ARTICLE)) {
            Matcher m = p.matcher(s);
            while (m.find()) if (!EN_NOT_A_LAW.matcher(m.group("law")).find()) add(out, m, norm(m.group("law")));
        }
        Matcher enAny = EN_ANY_ARTICLE.matcher(s);
        while (enAny.find()) {
            int n = number(enAny);
            if (n <= 0) continue;
            if (strict) {
                if (n < STATUTE_SIZED || EN_CONTRACT_AFTER.matcher(s.substring(enAny.end(), Math.min(s.length(), enAny.end() + 60))).find()) continue;
                add(out, enAny, null);
            } else {
                out.add(article(enAny.start(), enAny.end(), null, articleNumber(enAny)));
            }
        }
        return out;
    }

    private static final Pattern EN_CONTRACT_AFTER = Pattern.compile(
            "^\\s*(?:of|in|under)\\s+(?:the\\s+)?(?:[A-Za-z][\\w-]{0,20}\\s+){0,3}(?i:contract|agreement|lease|deed|nda)\\b");

    private static void ranges(String s, Set<Range> out) {
        for (Pattern p : List.of(RANGE, EN_RANGE)) {
            Matcher m = p.matcher(s);
            while (m.find()) {
                int from = number(m), to = endOf(m.group("to"));
                if (from == 0 || to <= from) continue;
                String named = p == EN_RANGE ? m.group("law") : null;
                if (named == null) named = lawBefore(s, m.start());
                out.add(new Range(named == null || EN_NOT_A_LAW.matcher(named).find() ? null : norm(named), from, to));
            }
        }
    }

    private static final Pattern TITLE_BEFORE = Pattern.compile("《([^《》\\n]{2,60})》[^。；;\\n《》]{0,40}$");
    private static final Pattern EN_LAW_BEFORE = Pattern.compile("\\b(" + EN_LAW + "),?\\s$");

    /** 连续条文前面写着的法名：同一句里的书名号，或紧挨着的法名；没有返回 null。 */
    private static String lawBefore(String s, int at) {
        String before = s.substring(Math.max(0, at - 110), at);
        for (Pattern p : List.of(TITLE_BEFORE, EN_LAW_BEFORE)) {
            Matcher m = p.matcher(before);
            if (m.find()) return m.group(1);
        }
        String near = before.strip();
        return LawAliases.namesLongestFirst().stream().filter(near::endsWith).findFirst().orElse(null);
    }

    /** 「请解释第三条」里的解释是动词；光写「解释」两个字、条号又小的，认不准，不说。 */
    private static boolean asVerb(String s, Matcher m) {
        return "解释".equals(m.group("name")) && number(m) <= 30 && !(m.start() > 0 && "该》".indexOf(s.charAt(m.start() - 1)) >= 0);
    }

    /** 已经认出来的那一段里不再认第二次。 */
    private static void add(List<Hit> out, Matcher m, String law) {
        int n = number(m);
        if (n > 0 && out.stream().noneMatch(h -> h.law != null && m.start() < h.end && m.end() > h.start)) out.add(article(m.start(), m.end(), law, articleNumber(m)));
    }

    private static Hit article(int start, int end, String law, String n) {
        Hit h = new Hit(start, end);
        h.law = law;
        h.article = n;
        return h;
    }

    private static int number(Matcher m) {
        return number(m.group("art"));
    }

    private static int number(String s) {
        Long n = ChineseNumerals.parse(s);
        return n == null || n < 1 || n > 9999 ? 0 : n.intValue();
    }

    /** 一段条文的末条，多大都算：写到第十万条，中间的照样有出处。 */
    private static int endOf(String s) {
        Long n = ChineseNumerals.parse(s);
        return n != null ? n.intValue() : s.matches("\\d+") ? Integer.MAX_VALUE : 0;
    }

    /** 「585」；「第133条之一」「Article 133-1」→「133.1」。「584-586」是连续条文，不是之几。 */
    private static String articleNumber(Matcher m) {
        int n = number(m), sub = m.group("sub") == null ? 0 : number(m.group("sub"));
        return sub > 0 && sub < n ? n + "." + sub : String.valueOf(n);
    }

    /** 别名表里的法律、名字一看就是法律法规的；「《保密管理规定》」「《解除通知》」可能就是案件里的文件，不算。 */
    private static boolean isLawTitle(String title) {
        return LawAliases.isKnown(title) || title.matches(".*(?:(?<![办方])法|法典|条例|(?<!合同)解释)")
                || title.matches(".*(?:最高人民|最高院|最高法|中华人民共和国|国务院|全国|民间借贷|民事诉讼|九民).*");
    }

    private static String interpretation(String name) {
        return norm(name.replaceAll("[《》]", "").replaceFirst("民间借贷(?:司法)?规定$", "民间借贷司法解释"));
    }

    /** 归一后的法名：表内法律用规范简称；司法解释去掉套话、以 * 结尾；英文有对应中文的换成中文，其余小写。 */
    static String norm(String title) {
        String t = title.replaceAll("[\\s〈〉《》“”\"]", "").replaceAll("[(（][^()（）]*[)）]", "");
        if (t.chars().noneMatch(c -> c >= 0x4E00 && c <= 0x9FFF)) {
            String en = title.toLowerCase(Locale.ROOT).strip().replaceFirst("^the\\s+", "").replaceAll("\\s+", " ");
            for (var e : EN_NAMES.entrySet()) if (en.contains(e.getKey())) return e.getValue();
            return en;
        }
        String known = LawAliases.canonicalShort(t);
        if (known != null) return known;
        t = t.replace("中华人民共和国", "");
        if (!t.startsWith("最高") && !t.endsWith("解释") && !t.contains("民间借贷")) return t;
        t = t.replaceFirst("(?:司法解释|解释|规定|决定|批复|意见|纪要)$", "")
                .replaceAll("最高人民法院|最高人民检察院|最高院|最高法|关于|适用法律|适用|若干|问题|审理|案件|纠纷|具体|应用|的", "");
        for (String name : List.of(t, t + "法")) if (LawAliases.isKnown(name)) t = LawAliases.canonicalShort(name);   // 「民诉法解释」「民诉解释」
        return t + "*";
    }

    /** 说不准是不是同一部时当作是：条号已经一样了，宁可不提醒。 */
    static boolean sameLaw(String a, String b) {
        if (a.equals(b)) return true;
        boolean ia = a.endsWith("*"), ib = b.endsWith("*");
        if (ia != ib) return !ia && ascii(a) || !ib && ascii(b);
        if (ia) return mayBeSame(a.substring(0, a.length() - 1), b.substring(0, b.length() - 1));
        // 英文名没有对应中文、另一份是中文：对不上名字，认不准就当有
        if (ascii(a) != ascii(b)) return true;
        // 《劳动合同法实施条例》不是《劳动合同法》
        return a.matches(LOWER_RANK) == b.matches(LOWER_RANK) && mayBeSame(a, b);
    }

    private static final String LOWER_RANK = ".*(?:条例|细则|办法|规定|决定)";

    /** 一个名字的字按顺序都在另一个里：简称与全称（「建工」与「建设工程」）；表里两部不同的法律不会是同一部。 */
    private static boolean mayBeSame(String a, String b) {
        return !(LawAliases.isKnown(a) && LawAliases.isKnown(b) && !a.equals(b)) && (abbreviates(a, b) || abbreviates(b, a));
    }

    private static boolean abbreviates(String brief, String full) {
        int at = 0;
        for (int i = 0; i < full.length() && at < brief.length(); i++) if (full.charAt(i) == brief.charAt(at)) at++;
        return at == brief.length();
    }

    private static boolean ascii(String s) {
        return s.chars().noneMatch(c -> c >= 0x4E00 && c <= 0x9FFF);
    }

    private static void lawsNamed(String s, Set<String> laws) {
        Matcher m = Pattern.compile("《([^《》\\n]{2,60})》").matcher(s);
        while (m.find()) laws.add(norm(m.group(1)));
        for (String name : LawAliases.namesLongestFirst()) if (s.contains(name)) laws.add(LawAliases.canonicalShort(name));
        if (s.contains("司法解释")) laws.add("*");
        m = EN_ANY_LAW.matcher(s);
        while (m.find()) if (!EN_NOT_A_LAW.matcher(m.group()).find()) laws.add(norm(m.group()));
    }

    /** 开头几行里单独一行就是法名的，是法律全文：小条号也不必每条都带法名。 */
    private static boolean isStatute(String s) {
        return s.substring(0, Math.min(s.length(), 600)).lines().map(l -> l.replaceAll("[\\s#《》]|[(（][^()（）]*[)）]", "")).filter(l -> !l.isEmpty()).limit(6)
                .anyMatch(l -> l.length() <= 60 && (LawAliases.isKnown(l) || l.matches("(?:最高人民法院关于|中华人民共和国).*(?:解释|规定|条例|法)")));
    }

    private static boolean in(Item i, Doc d) {
        if (i.article() == null) return i.lpr() ? d.lpr().contains(i.value()) : d.rates().stream().anyMatch(r -> sameRate(i.value(), i.slack(), r));
        List<Range> around = d.ranges().stream().filter(r -> r.covers(i.article())).toList();
        if (around.isEmpty() && !d.articles().contains(i.article())) return false;
        if (i.law() == null || around.stream().anyMatch(r -> r.law() != null && sourceSameLaw(i.law(), r.law()))) return true;
        String no = "#" + i.article();
        if (d.cites().stream().anyMatch(c -> c.endsWith(no) && sourceSameLaw(i.law(), c.substring(0, c.length() - no.length())))) return true;
        return (d.authority() || new BigDecimal(i.article()).intValue() >= STATUTE_SIZED) && d.laws().stream().anyMatch(l -> sourceSameLaw(i.law(), l));
    }

    /** 核对出处时的同一部法：一边是对不上中文的英文名（「Companies Act」）、另一边是中文名，认不准，不算（#2924 r12 BLOCKING 3）。 */
    private static boolean sourceSameLaw(String a, String b) {
        return english(a) == english(b) && sameLaw(a, b);
    }

    /** 英文法名（只有「*」的「解释」不算）。 */
    private static boolean english(String law) {
        return !law.replace("*", "").isEmpty() && ascii(law);
    }

    private static List<Hit> rates(String s) {
        List<Hit> out = new ArrayList<>();
        Matcher m = PERCENT.matcher(s);
        while (m.find()) {
            int places = m.group(2).equals("‰") ? 3 : m.group(2).equals("‱") ? 4 : 2;
            rate(out, m, new BigDecimal(m.group(1)), places);
        }
        m = FRACTION.matcher(s);
        while (m.find()) {
            BigDecimal n = han(m.group(2));
            if (n != null) rate(out, m, n, m.group(1).equals("百") ? 2 : m.group(1).equals("千") ? 3 : 4);
        }
        return out;
    }

    private static void rate(List<Hit> out, Matcher m, BigDecimal n, int places) {
        BigDecimal v = n.movePointLeft(places);
        if (v.signum() == 0 || v.compareTo(BigDecimal.TEN) > 0) return;
        Hit h = new Hit(m.start(), m.end());
        h.ulp = BigDecimal.ONE.movePointLeft(places + n.scale());
        h.value = key(v);
        out.add(h);
    }

    private static BigDecimal key(BigDecimal v) {
        return v.signum() == 0 ? BigDecimal.ZERO : new BigDecimal(v.stripTrailingZeros().toPlainString());
    }

    /** 「点五」「五点五」「四十」「24」「1.5」。 */
    private static BigDecimal han(String t) {
        if (Character.isDigit(t.charAt(0)) && t.charAt(0) < 128) return new BigDecimal(t);
        String[] p = t.split("点");
        Long whole = "零".equals(p[0]) || "〇".equals(p[0]) ? Long.valueOf(0) : ChineseNumerals.parse(p[0]);
        if (whole == null) return null;
        StringBuilder b = new StringBuilder(whole.toString());
        if (p.length > 1) {
            b.append('.');
            for (char c : p[1].toCharArray()) b.append(c == '〇' ? 0 : "零一二三四五六七八九".indexOf(c));
        }
        return new BigDecimal(b.toString());
    }

    private static List<Hit> multiples(String s) {
        List<Hit> out = new ArrayList<>();
        for (Pattern p : LPR_TIMES) {
            Matcher m = p.matcher(s);
            while (m.find()) {
                Integer word = EN_TIMES.get(m.group(1).toLowerCase(Locale.ROOT));
                multiple(out, m, word != null ? BigDecimal.valueOf(word) : han(m.group(1)));
            }
        }
        Matcher m = LPR_PLUS.matcher(s);
        while (m.find()) multiple(out, m, BigDecimal.ONE.add(new BigDecimal(m.group(1)).movePointLeft(2)));
        m = LPR_PERCENT.matcher(s);
        while (m.find()) multiple(out, m, new BigDecimal(m.group(1)).movePointLeft(2));
        return out;
    }

    private static void multiple(List<Hit> out, Matcher m, BigDecimal n) {
        if (n == null || n.compareTo(BigDecimal.ONE) <= 0 || out.stream().anyMatch(h -> m.start() < h.end && m.end() > h.start)) return;
        Hit h = new Hit(m.start(), m.end());
        h.lpr = true;
        h.value = key(n);
        out.add(h);
    }

    /** 同一分句里有利息字样，而且不是款项、股权的比例。 */
    private static boolean isInterest(String s, Hit r) {
        int from = clauseStart(s, r.start), to = clauseEnd(s, r.end);
        String clause = s.substring(from, to);
        // 「年利率（24%）」：括号里只有这个数，看括号前面那一分句
        if (from > 0 && "(（".indexOf(s.charAt(from - 1)) >= 0 && ONLY_A_LEAD.matcher(s.substring(from, r.start)).matches()
                && s.substring(r.end, to).isBlank()) {
            clause = s.substring(clauseStart(s, from - 1), from - 1);
        }
        return INTEREST.matcher(clause).find() && !NOT_INTEREST.matcher(clause).find()
                && !SHARE_BEFORE.matcher(s.substring(from, r.start)).find() && !SHARE_AFTER.matcher(s.substring(r.end, to)).find();
    }

    private static boolean isPeriodic(String s, Hit r) {
        return r.value.compareTo(new BigDecimal("0.01")) < 0   // 千分之几、万分之几：合同里的日率
                || PER_PERIOD.matcher(s.substring(clauseStart(s, r.start), r.start)).find()
                || PER_PERIOD_AFTER.matcher(s.substring(r.end, Math.min(s.length(), r.end + 12))).find();
    }

    private static int clauseStart(String s, int at) {
        int i = at;
        while (i > 0 && at - i < 200 && !breaks(s, i - 1)) i--;
        return i;
    }

    private static int clauseEnd(String s, int at) {
        int i = at;
        while (i < s.length() && i - at < 200 && !breaks(s, i)) i++;
        return i;
    }

    private static boolean breaks(String s, int i) {
        char c = s.charAt(i);
        if ("，。；;！？!?\n|（）()".indexOf(c) >= 0) return true;
        boolean digitNext = i + 1 < s.length() && Character.isDigit(s.charAt(i + 1));
        return c == ',' && !digitNext || c == '.' && i + 1 < s.length() && s.charAt(i + 1) == ' ' && !(i > 0 && s.charAt(i - 1) == 'a');
    }

    private static BigDecimal slack(String s, Hit r) {
        boolean about = ABOUT.matcher(s.substring(Math.max(0, r.start - 16), r.start)).find()
                || s.startsWith("左右", Math.min(s.length(), r.end));
        return about ? r.ulp : r.ulp.divide(BigDecimal.valueOf(2));
    }

    /** 同一个利率，或日、月、年之间折算出来的。 */
    private static boolean sameRate(BigDecimal v, BigDecimal slack, BigDecimal source) {
        if (v.subtract(source).abs().compareTo(slack) <= 0) return true;
        for (int days : PERIODS) {
            BigDecimal d = BigDecimal.valueOf(days);
            if (v.subtract(source.multiply(d)).abs().compareTo(slack) <= 0) return true;
            if (v.subtract(source.divide(d, MathContext.DECIMAL64)).abs().compareTo(slack) <= 0) return true;
        }
        return false;
    }

    private static List<int[]> sentences(String s) {
        List<int[]> out = new ArrayList<>();
        Matcher m = SENTENCE_END.matcher(s);
        int from = 0;
        while (m.find()) {
            out.add(new int[]{from, m.end()});
            from = m.end();
        }
        if (from < s.length()) out.add(new int[]{from, s.length()});
        return out;
    }

    private static final Map<Character, Character> PLAIN = new HashMap<>();
    static {
        String from = "％．條釋規約貸報價編總則審實萬點倍兩貳參陸買賣與壟償託複採", to = "%.条释规约贷报价编总则审实万点倍两贰叁陆买卖与垄偿托复采";
        for (int i = 0; i < from.length(); i++) PLAIN.put(from.charAt(i), to.charAt(i));
        for (char c = '０'; c <= '９'; c++) PLAIN.put(c, (char) (c - '０' + '0'));
        // 其余繁体字借用界面文案那张简繁表反着查；「著」留着，它在《著作权法》里就是简体
        String simplified = java.util.stream.IntStream.rangeClosed(0x4E00, 0x9FFF).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        String traditional = ZhHantConverter.toTraditional(simplified);
        for (int i = 0; i < simplified.length(); i++) if (traditional.charAt(i) != simplified.charAt(i) && traditional.charAt(i) != '著') PLAIN.putIfAbsent(traditional.charAt(i), simplified.charAt(i));
        PLAIN.put('\u00A0', ' ');
        PLAIN.put('\u3000', ' ');
    }

    /** 全角数字、繁体字和台湾用词（「網路安全法」）换成常用写法；字数一样，位置不变。 */
    static String plain(String text) {
        StringBuilder b = new StringBuilder(text);
        for (int i = 0; i < b.length(); i++) {
            Character c = PLAIN.get(b.charAt(i));
            if (c != null) b.setCharAt(i, c);
        }
        return b.toString().replace("资讯", "信息").replace("网路", "网络").replace("资料安全法", "数据安全法");
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.io.IOException;
import java.io.InputStream;
import java.lang.Character.UnicodeScript;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 建议语里的人名、案件名、文件名、金额必须有依据（dev-board#2821）。纯函数，宁可丢，不可放错：
 * 一个词既不在常用词表（{@code ai/suggestion-common-words.txt}）里，又没有在依据里整个出现过，就当它可能是编的名字，整条不要。
 *
 * <p>依据分两份：{@code spoken}（这几轮对话的可见文字）与 {@code facts}（案件名、文件名、当前文档正文）。
 * {@code withdrawn} 是律师拒绝或撤销 AI 改动之前说过的话（dev-board#2793）：里面出现过的词，只有 facts 里也有才算数。
 *
 * <p>中文没有词界，「整个出现」按词表判：两侧若紧挨汉字，得是词表里的词或虚字，而且不能有词跨在边上
 *（「对方律师」不是「方律师」，「李明华」不是「李明」，名字后面接着别的话不要紧，「其中信息」不是「中信」）。
 *
 * <p>认不出的：完全由常用词拼成的名字（没有称呼时）；英文以外的外文里全小写的名字。
 */
final class SuggestionGrounding {

    /** 依据最多看这么长；整件事最多花这么久，超了按「没有依据」丢。 */
    static final int MAX_SCAN = 200_000;
    static volatile long budgetMillis = 200;

    private static final Map<String, Set<String>> WORDS = load();
    /** 汉字词：常用词、称呼、机构。后两种单独出现时还要看前面（{@link #partOfAName}）。 */
    private static final Set<String> HAN = union("han", "title", "org");
    private static final Set<String> ENGLISH = union("en", "start", "latin");
    private static final int LONGEST_WORD = HAN.stream().mapToInt(String::length).max().orElse(0);
    /** 名字最长这么多字。 */
    private static final int LONGEST_NAME = 40;
    /** 既是虚字又是姓：后面紧跟方位、动作单字时按姓名算（「向前」「于中」）。 */
    private static final String SURNAME_PARTICLES = "向于於和应應时時从從能都那查段项項", NOT_AFTER_THEM = "前后後上下中内內外里裡来來去出件版稿款案新整";
    /** 量词也是姓：前面要有数目或指代。 */
    private static final String MEASURES = "段项項", COUNTS = "一二两兩三四五六七八九十几幾这這那该該此本每各多某";

    /** 两个字、以姓开头（复姓三个字）的，可能是更长的名字的前半截：「李明」对「李明华」。 */
    private static final Pattern MAYBE_CUT_SHORT = Pattern.compile("(?:欧阳|歐陽|上官|司马|司馬|诸葛|諸葛|司徒|东方|東方|皇甫|尉迟|尉遲|公孙|公孫|慕容|夏侯|令狐|端木).|"
            + "[赵趙钱錢孙孫李周吴吳郑鄭王冯馮陈陳褚卫衛蒋蔣沈韩韓杨楊朱秦尤许許何吕呂施张張孔曹严嚴华華金魏陶姜戚谢謝邹鄒喻柏窦竇章云雲苏蘇潘葛奚范彭郎鲁魯韦韋昌马馬苗凤鳳花方俞任袁柳史唐费費廉岑薛雷贺賀倪汤湯滕殷罗羅毕畢郝邬安常乐樂于時时傅皮卞齐齊康伍余元卜顾顧孟平黄黃和穆萧蕭尹姚邵湛汪祁毛禹狄米贝貝明臧计計伏成戴谈談宋茅庞龐熊纪紀舒屈项項祝董梁杜阮蓝藍闵閔席季麻强強贾賈路娄婁危江童颜顏郭梅盛林刁钟鍾徐邱骆駱高夏蔡田樊胡凌霍虞万萬支柯管卢盧莫房裘缪繆干解应應宗丁宣邓鄧郁单單杭洪包诸諸左石崔吉龚龔程邢裴陆陸荣榮翁荀惠曲封储儲靳段焦巴谷车車侯全班秋仲伊宫宮宁寧仇栾欒甘厉厲祖武符刘劉景詹束龙龍叶葉幸司黎薄白怀懷蒲从從索卓蔺藺屠蒙池乔喬阴陰能苍蒼双雙闻聞党黨翟谭譚贡貢姬申扶冉雍桑桂牛寿壽通边邊燕冀尚农農温溫庄莊晏柴瞿阎閻充连連习習艾容向古易廖庾终終步都耿满滿弘匡国國文寇广廣东東欧歐利师師巩鞏聂聶关關荆荊游竺权權盖蓋益桓公岳帅帥况況有琴商佘佟肖涂兰蘭代曾初查付沙敖冷辛阚闞那简簡饶饒空丛叢覃邸仝撒区區].(?<!总|總|某)");

    private static final String NUM = "[零〇一二两兩三四五六七八九十百千万萬亿億半]", NUM_EN = "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|"
            + "(?:thir|four|fif|six|seven|eigh|nine)teen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|half)";
    private static final String CURRENCY = "(?:USD|CNY|RMB|EUR|GBP|HKD|JPY|人民币|人民幣|港币|港幣|美元|欧元|歐元|港元|日元)";
    private static final String UNIT_ZH = "(?:" + CURRENCY + "|元|块|塊|股|倍|人|吨|噸|户|戶|亩|畝|平方米)";
    private static final String UNIT_EN = "(?i:percent|hundred|thousand|million|billion|grand|dollars?|euros?|pounds?|yuan|bn|[km])\\b";
    /** 「列出3个风险点」「the top 3 risks」是要几条，不是事实。 */
    private static final Pattern HOW_MANY = Pattern.compile("(?<![\\d.第])(?:10|[1-9])(?=[个個](?![点點月])|[条條点點种種份])|(?i:(?<=\\b(?:top|main|key|first) )(?:10|[1-9])(?= [a-z]))");
    private static final Pattern NUMBER = Pattern.compile("(?:(?:US|HK)?[$€£¥₩₹]|" + CURRENCY + " ?)?\\d{1,30}(?:[.:/-]\\d{1,30}){0,6}"
            + "(?:[%‰]|[百千万萬亿億]{0,2}" + UNIT_ZH + "|[百千万萬亿億]{1,2}|(?: ?" + UNIT_EN + "){1,2}| " + CURRENCY + ")?");
    private static final Pattern SPELLED = Pattern.compile("第" + NUM + "{1,6}[条條款章节節]|" + NUM + "{1,8}分之" + NUM + "{1,8}|一半|三一|" + NUM + "{1,3}[个個][点點]|" + NUM + "{1,12}(?:" + UNIT_ZH + "|折)"
            + "|(?i:\\b(?:half )?(?:an?|" + NUM_EN + ")(?:[ -](?:and )?" + NUM_EN + "){0,8}[ -]" + UNIT_EN + ")");
    /** 依据里的数字后面 / 前面接着这些，就是另一个数。 */
    private static final Pattern NUMBER_GOES_ON = Pattern.compile("[.:/-]\\d|[%‰百千万萬亿億]| ?" + UNIT_EN);
    private static final Pattern NUMBER_BEFORE = Pattern.compile("(?:\\d[.:/-]|" + NUM + "|(?i:\\b" + NUM_EN + "(?: and)?[ -]))\\z"), STARTS_AS_NUMBER = Pattern.compile("[$€£¥₩₹]|\\d|" + NUM + "|(?i:" + NUM_EN + "\\b)");
    private static final Pattern QUOTED = Pattern.compile("《([^《》]{1,240})》|「([^「」]{1,240})」|『([^『』]{1,240})』|“([^“”]{1,240})”|\"([^\"]{1,240})\"|【([^【】]{1,240})】");
    private static final Pattern EXTENSION = Pattern.compile("\\.(?i:docx?|pdf|xlsx?|pptx?|txt|md|csv|rtf|wps|zip|eml|msg|jpe?g|png)(?![A-Za-z0-9])");
    private static final String FILE_EDGE = "，。、；：？！,;:?!()\"“”「」『』《》【】`*|/\\\n";
    /** 大写名字往后还没完：「Grace Period」「Bill of Lading」「Chen v Riverstone」；公司后缀不算。 */
    private static final Pattern NAME_GOES_ON = Pattern.compile(" (?:v |of |& )?(?=\\p{Lu})(?!(?:LLC|LLP|Inc|Ltd|Corp|Co|PLC|GmbH)\\b)");
    private static final Pattern VERSUS = Pattern.compile("(?<![\\p{L}\\p{N}.])(?i:vs?\\.?|versus)\\s{1,8}");

    private final String spoken, facts, withdrawn, lowerSpoken, lowerFacts, lowerWithdrawn;
    private final boolean english;
    private final long deadline = System.nanoTime() + budgetMillis * 1_000_000;
    private final Map<String, Boolean> seen = new HashMap<>();

    private SuggestionGrounding(String spoken, String facts, String withdrawn, boolean english) {
        this.spoken = normalize(spoken.substring(Math.max(0, spoken.length() - MAX_SCAN)));
        this.facts = normalize(facts.substring(0, Math.min(facts.length(), MAX_SCAN)));
        this.withdrawn = normalize(withdrawn);
        this.lowerSpoken = this.spoken.toLowerCase(Locale.ROOT);
        this.lowerFacts = this.facts.toLowerCase(Locale.ROOT);
        this.lowerWithdrawn = this.withdrawn.toLowerCase(Locale.ROOT);
        this.english = english;
    }

    static boolean grounded(String suggestion, String spoken, String facts, Collection<String> fileNames, String withdrawn) {
        return grounded(suggestion, spoken, facts, fileNames, withdrawn, true);
    }

    /** 这条建议里每一处具体指称都有依据；完全没有具体指称也算。english=false：别的外文，小写词不查词表。 */
    static boolean grounded(String suggestion, String spoken, String facts, Collection<String> fileNames, String withdrawn, boolean english) {
        if (withdrawn.length() > MAX_SCAN) return false;
        return new SuggestionGrounding(spoken, String.join("\n", fileNames) + "\n" + facts, withdrawn, english).covers(normalize(suggestion));
    }

    private boolean covers(String text) {
        for (Matcher m = QUOTED.matcher(text); m.find(); )
            for (int g = 1; g <= m.groupCount(); g++) if (m.group(g) != null && !known(m.group(g).trim())) return false;
        text = withoutFiles(text);
        if (text == null) return false;
        text = HOW_MANY.matcher(text).replaceAll("");
        for (Pattern p : List.of(NUMBER, SPELLED)) {
            StringBuilder rest = new StringBuilder();
            int done = 0;
            for (Matcher m = p.matcher(text); m.find(); ) {
                int from = m.start();
                while (from > 0 && isWord(text.charAt(from)) && isWord(text.charAt(from - 1))) from--;   // 「v2」整个算一个词
                if (!known(text.substring(from, m.end()))) return false;
                rest.append(text, done, Math.max(done, from)).append(' ');
                done = m.end();
            }
            text = rest.append(text.substring(done)).toString();
        }
        return wordsKnown(text);
    }

    private boolean wordsKnown(String text) {
        for (int i = 0; i < text.length(); ) {
            char c = text.charAt(i);
            int end = i + 1;
            if (isHan(c)) {
                while (end < text.length() && isHan(text.charAt(end))) end++;
                if (!hanKnown(text.substring(i, end))) return false;
            } else if (isKatakana(c)) {
                while (end < text.length() && isKatakana(text.charAt(end))) end++;
                if (!known(text.substring(i, end))) return false;
            } else if (Character.isSurrogate(c) && Character.isLetter(text.codePointAt(i))) {
                return false;   // 生僻字多半是人名用字，不细分
            } else if (isWord(c)) {
                end = wordEnd(text, i);
                String word = text.substring(i, end), lower = word.toLowerCase(Locale.ROOT);
                if (word.codePoints().anyMatch(Character::isUpperCase)) {
                    boolean opens = i == 0 || ".?!:;。？！：；\n\"“(".indexOf(text.charAt(i - 1)) >= 0;
                    if (!WORDS.get("latin").contains(lower) && !(opens && WORDS.get("start").contains(lower))) {
                        // 连着的大写词是一个名字，要整个出现过
                        for (Matcher m = NAME_GOES_ON.matcher(text); end < text.length() && m.region(end, text.length()).lookingAt(); ) end = wordEnd(text, m.end());
                        String name = text.substring(i, end);
                        if (!known(name.endsWith("'s") ? name.substring(0, name.length() - 2) : name)) return false;
                    }
                } else if (word.codePoints().anyMatch(p -> Character.getType(p) == Character.OTHER_LETTER) ? !known(word) : english && !plainEnglish(lower)) {
                    return false;
                }
            }
            i = end;
        }
        return true;
    }

    /** 小写英文词：词表里有（去掉词尾再查），或依据里有；连字符连着的逐个看。 */
    private boolean plainEnglish(String word) {
        for (String part : word.endsWith("'s") ? new String[] {word.substring(0, word.length() - 2)} : word.split("-")) {
            boolean found = ENGLISH.contains(part) || part.length() == 1;
            for (String ending : List.of("s", "es", "ed", "d", "ing", "ly", "r")) {
                if (found || !part.endsWith(ending) || part.length() < ending.length() + 3) continue;
                String stem = part.substring(0, part.length() - ending.length());
                int n = stem.length();
                found = ENGLISH.contains(stem) || ending.equals("ing") && ENGLISH.contains(stem + "e") || stem.endsWith("i") && ENGLISH.contains(stem.substring(0, n - 1) + "y")
                        || stem.charAt(n - 1) == stem.charAt(n - 2) && ENGLISH.contains(stem.substring(0, n - 1));
            }
            if (!found && !known(part)) return false;
        }
        return true;
    }

    /** 一串汉字能不能全部拆成词表里的词、虚字，或依据里整个出现过的片段。 */
    private boolean hanKnown(String run) {
        boolean[] reach = new boolean[run.length() + 1];
        reach[0] = true;
        for (int i = 0; i < run.length(); i++) {
            if (!reach[i]) continue;
            if (singleAt(run, i)) reach[i + 1] = true;
            boolean partOfAName = partOfAName(run, i), mentioned = true;
            for (int n = 2; n <= LONGEST_NAME && i + n <= run.length(); n++) {
                String piece = run.substring(i, i + n);
                mentioned = mentioned && (facts.contains(piece) || spoken.contains(piece));
                if (!mentioned && n > LONGEST_WORD) break;
                if (!reach[i + n] && (HAN.contains(piece) && !(partOfAName && isTitleOrOrg(piece)) || mentioned && !partOfAName && known(piece))) reach[i + n] = true;
            }
        }
        return reach[run.length()];
    }

    private static boolean singleAt(String run, int i) {
        char c = run.charAt(i), before = i == 0 ? ' ' : run.charAt(i - 1);
        return isFunctionWord(c) && !(MEASURES.indexOf(c) >= 0 && COUNTS.indexOf(before) < 0)
                && !(SURNAME_PARTICLES.indexOf(before) >= 0 && NOT_AFTER_THEM.indexOf(c) >= 0);
    }

    /** 「陈律师」「建设银行」是名字，「对方律师」「向银行」不是：称呼与机构只有在开头，或前面是列出来的词时才当普通词。 */
    private static boolean partOfAName(String run, int at) {
        String before = run.substring(0, at);
        return at > 0 && List.of("title", "org").stream().anyMatch(kind -> WORDS.get(kind).stream().anyMatch(w -> run.startsWith(w, at))
                && WORDS.get("before-" + kind).stream().noneMatch(before::endsWith));
    }

    private static boolean isTitleOrOrg(String word) { return WORDS.get("title").contains(word) || WORDS.get("org").contains(word); }

    /** 文件名核对过就去掉，对不上返回 null。「采购合同.docx」不能因为有「合同.docx」就过，所以前面紧挨着的只能是动词、虚字。 */
    private String withoutFiles(String text) {
        for (Matcher m = EXTENSION.matcher(text); m.find(); m = EXTENSION.matcher(text)) {
            int from = Math.max(0, m.start() - 240);
            while (from < m.start() && !(startsAFileName(text, from, m.start()) && known("\n" + text.substring(from, m.end())))) from++;
            if (from == m.start()) return null;
            text = text.substring(0, from) + " " + text.substring(m.end());
        }
        return text;
    }

    private static boolean startsAFileName(String text, int from, int dot) {
        String before = text.substring(0, from).stripTrailing();
        if (before.isEmpty() || FILE_EDGE.indexOf(before.charAt(before.length() - 1)) >= 0) return true;
        if (isWord(text.charAt(from - 1)) && isWord(text.charAt(from))) return false;
        // 「审查报告.docx」本身就像文件名：动词后面至少三个字才认
        return WORDS.get("before-file").stream().anyMatch(w -> (w.length() == 1 && isHan(w.charAt(0)) || dot - from > 2) && before.toLowerCase(Locale.ROOT).endsWith(w)
                && (isHan(w.charAt(0)) || before.length() == w.length() || !isWord(before.charAt(before.length() - w.length() - 1))));
    }

    /** 前面带换行的词是文件名：依据里它前面得是行首或标点。 */
    private boolean known(String term) {
        // 文件名、带数字的不分大小写：「股东协议V3」就是「股东协议v3.docx」
        if (term.startsWith("\n") || term.chars().anyMatch(Character::isDigit)) {
            String lower = term.toLowerCase(Locale.ROOT);
            return seen.computeIfAbsent(lower, t -> occurs(lowerFacts, t, false) || occurs(lowerSpoken, t, false) && !lowerWithdrawn.contains(t.strip()));
        }
        return seen.computeIfAbsent(term, t -> !t.isBlank() && (in(facts, t) || in(spoken, t) && !withdrawn.contains(t.strip()) && !withdrawn.contains(upper(t.strip()))));
    }

    private boolean in(String text, String term) { return occurs(text, term, false) || !term.equals(upper(term)) && occurs(text, upper(term), true); }

    private static String upper(String term) { return term.toUpperCase(Locale.ROOT).replace(" V ", " v "); }

    /** 整词、整个数字地出现过。allCaps：依据是全大写的标题，几个词的名字后面有没有更多大写词看不出来，不查。 */
    private boolean occurs(String text, String raw, boolean allCaps) {
        boolean file = raw.startsWith("\n");
        String term = file ? raw.substring(1) : raw;
        char first = term.charAt(0), last = term.charAt(term.length() - 1);
        boolean number = !file && STARTS_AS_NUMBER.matcher(term).lookingAt(), name = Character.isUpperCase(first) && !(allCaps && term.contains(" "));
        boolean mayGoOn = MAYBE_CUT_SHORT.matcher(term).matches();
        for (int at = text.indexOf(term); at >= 0; at = text.indexOf(term, at + 1)) {
            if (System.nanoTime() > deadline) return false;
            int end = at + term.length();
            char before = at == 0 ? '\n' : text.charAt(at - 1), after = end == text.length() ? '\n' : text.charAt(end);
            if (file) {
                if (FILE_EDGE.indexOf(before) >= 0 && !isWord(after)) return true;
                continue;
            }
            if (isWord(first) && isWord(before) || isWord(last) && isWord(after)) continue;
            if (number && NUMBER_BEFORE.matcher(text.substring(Math.max(0, at - 14), at)).find()) continue;
            if (Character.isDigit(last) && NUMBER_GOES_ON.matcher(text).region(end, text.length()).lookingAt()) continue;
            if (name && NAME_GOES_ON.matcher(text).region(end, text.length()).lookingAt()) continue;
            if (!number && (isHan(first) && !hanEdge(text, at, -1, true) || isHan(last) && !hanEdge(text, end, 0, mayGoOn))) continue;
            return true;
        }
        return false;
    }

    /** 这里是不是中文的词界：外侧不是汉字；或没有词跨过去，而且（strict）外侧挨着的是虚字或词表里的词。前面一律 strict；后面只有名字可能没完时才要。outside：外侧那个字相对 at 的位置。 */
    private static boolean hanEdge(String text, int at, int outside, boolean strict) {
        if (at == 0 || at == text.length() || !isHan(text.charAt(at + outside))) return true;
        boolean touches = !strict || isFunctionWord(text.charAt(at + outside));
        for (int from = Math.max(0, at - LONGEST_WORD + 1); from <= at; from++)
            for (int end = Math.max(at, from + 2); end <= Math.min(text.length(), from + LONGEST_WORD); end++) {
                if (!HAN.contains(text.substring(from, end))) continue;
                if (from < at && end > at) return false;
                touches |= outside < 0 ? end == at : from == at;
            }
        return touches;
    }

    /** 全半角、撇号、千分位、v. / vs. 归一；空白只留在两个外文词之间，换行留着当边界。 */
    static String normalize(String raw) {
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace('’', '\'').replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))", "");
        text = VERSUS.matcher(text).replaceAll("v ");
        StringBuilder out = new StringBuilder(text.length());
        boolean gap = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.getType(c) == Character.FORMAT) continue;
            if (Character.isWhitespace(c) && c != '\n') { gap = true; continue; }
            if (gap && !out.isEmpty() && isWord(out.charAt(out.length() - 1)) && isWord(c)) out.append(' ');
            gap = false;
            out.append(c);
        }
        return out.toString();
    }

    private static int wordEnd(String text, int from) {
        int end = from;
        while (end < text.length() && (isWord(text.charAt(end))
                || "'-&".indexOf(text.charAt(end)) >= 0 && end + 1 < text.length() && isWord(text.charAt(end + 1)))) end++;
        return end;
    }

    private static boolean isFunctionWord(char c) { return WORDS.get("han-single").contains(String.valueOf(c)); }

    private static boolean isHan(char c) { return UnicodeScript.of(c) == UnicodeScript.HAN; }

    private static boolean isKatakana(char c) { return UnicodeScript.of(c) == UnicodeScript.KATAKANA || c == 'ー'; }

    /** 外文字母、数字与附加符号；汉字和假名之间不留空白，不算。 */
    private static boolean isWord(char c) {
        if (c < 128) return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
        int type = Character.getType(c);
        return (Character.isLetterOrDigit(c) || type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK)
                && !isHan(c) && !isKatakana(c) && UnicodeScript.of(c) != UnicodeScript.HIRAGANA;
    }

    private static Set<String> union(String... kinds) {
        Set<String> all = new HashSet<>();
        for (String kind : kinds) all.addAll(WORDS.get(kind));
        return all;
    }

    private static Map<String, Set<String>> load() {
        try (InputStream in = SuggestionGrounding.class.getResourceAsStream("/ai/suggestion-common-words.txt")) {
            Map<String, Set<String>> words = new HashMap<>();
            Set<String> section = null;
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("#") || line.isBlank()) continue;
                if (line.startsWith("[")) words.put(line.substring(1, line.indexOf(']')), section = new HashSet<>());
                else section.addAll(List.of(line.trim().split("\\s+")));
            }
            return words;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import lombok.extern.slf4j.Slf4j;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回答里写着四位数年份的日期、后面紧跟的括号里只有星期（{@code 2027年1月5日（星期一）}）：与日历对不上就改对，其余一个字不动（dev-board#2662）。
 * <b>没写年份的日期从不碰</b>，不猜是哪一年；<b>拿不准就一个字不改</b>：引文、代码、材料里这一天就是这么写的、错的多半是日期的、
 * 这句话正在说星期写错了的，都不改。
 *
 * <p>流式与整段是同一套判断：日期照常流出，只压住它后面的这一个括号，最多 {@link #HOLD} 字；要改时再看到这句话说完（最多 {@link #LOOK} 字）。
 */
@Slf4j
public final class WeekdayFix {

    static final int HOLD = 32;
    /** 要改一处之前，先往右看到这句话结束；这么多字还没完就不改。 */
    static final int LOOK = 240;
    /** 一段最多看这么长，之后原样放过；材料合计超过这么长就不看，这一轮什么都不改；一行只往左看这么远。 */
    static final int MAX_TEXT = 200_000, MAX_SOURCES = 2_000_000;
    private static final int LINE = 200, TAIL = 48;

    private static final String MONTH = "(?:January|February|March|April|May|June|July|August|September|October|November|December|(?:Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sept?|Oct|Nov|Dec)\\.?)";
    /** 年份可以没有：那样的只用来看这句话里还说到哪一天，自己从不改。 */
    private static final String DATE = "(?<![\\d.\\-/年A-Za-z第])(?:(?:(?<y>\\d{4}) ?年 ?)?(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?日|(?<iy>\\d{4})(?<sep>[-/])(?<im>\\d{1,2})\\k<sep>(?<id>\\d{1,2})"
            + "|(?<mon>" + MONTH + ") (?<ed>\\d{1,2})(?:st|nd|rd|th)?(?:, (?<ey>\\d{4}))?|(?<ed2>\\d{1,2}) (?<mon2>" + MONTH + ")(?: (?<ey2>\\d{4}))?)";
    private static final Pattern ANY_DATE = Pattern.compile(DATE);
    private static final Pattern DATE_LAST = Pattern.compile(DATE + "(?:\\*\\*)?\\z");
    private static final Pattern ONLY_WEEKDAY = Pattern.compile("(?:(?:[本这這]|下{1,2})(?:[个個]|[周週](?=[周週星礼禮]))?)?(?<zw>周|週|星期|礼拜|禮拜)(?<zd>[一二三四五六日天])"
            + "|(?:(?i:this|next) )?(?<ew>Mon(?:day)?|Tue(?:s|sday)?|Wed(?:nesday)?|Thu(?:r|rs|rsday)?|Fri(?:day)?|Sat(?:urday)?|Sun(?:day)?)\\.?");
    private static final String[] EN = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    private static final String ZH_WEEKDAY = "(?:周|週|星期|礼拜|禮拜)([一二三四五六日天])(?![个個])", EN_WEEKDAY = "\\b(?i:(Mon(?:day)?|Tue(?:s|sday)?|Wed(?:nesday)?|Thu(?:r|rs|rsday)?|Fri(?:day)?|Sat(?:urday)?|Sun(?:day)?))\\b";
    /** 一处星期，中英文都算：组 1 中文的字，组 2 英文的词。 */
    private static final String A_WEEKDAY = "(?:" + ZH_WEEKDAY + "|" + EN_WEEKDAY + ")";
    private static final Pattern WEEKDAY = Pattern.compile(A_WEEKDAY);

    /** 转述文件怎么写的，不改。 */
    private static final Pattern CITED = Pattern.compile("(?i)(?:写的是|寫的是|印的是|写着|寫著|写明的是|写成|寫成|印成|误写|誤寫|原文|says?|prints?|printed|states?|reads|written)[^。；\\n]{0,40}\\z");
    /** 这句话在说星期（日期）写错了、改过了：两边都不动。「应为」只看括号右边。 */
    private static final Pattern FLAGGED = Pattern.compile("有误|有誤|错误|錯誤|写错|寫錯|印错|印錯|笔误|筆誤|不符|不对|不對|对不上|對不上|不一致|并非|並非|而非|(?<![个個两兩一二三四五六几幾数數\\d])星期(?![一二三四五六日天])|"
            + "(?i:\\b(?:incorrect|wrong|misprint(?:ed)?|typo|mistaken?|erroneous|error|mismatch|weekday|day of the week|does not match|doesn't match)\\b)");
    private static final Pattern FLAGGED_AFTER = Pattern.compile("[应應](?:当|當)?[为為是]|实为|實為|(?i:\\bshould (?:be|read|say)\\b)");
    private static final Pattern CHANGED = Pattern.compile("改|更正|替[换換]|(?i:\\b(?:chang|correct|replac|amend|updat)ed\\b)");
    /** 括号右边是文件名的后半截，什么扩展名都算；点号后面是空格或没有字了，是一句话完了。 */
    private static final Pattern FILE_NAME = Pattern.compile("\\A[^\\s，。；、（）()]{0,30}\\.[A-Za-z0-9]{1,8}(?![A-Za-z0-9])");
    /** 农历、民国、「2025或2026年…」这类：不是我们算得出的那一天。 */
    private static final Pattern NOT_OURS = Pattern.compile("(?:[或/、~_]|\\bor |[農农阴陰旧舊佛回藏][历曆][^，。；\\n]{0,12}|民[国國][^，。；\\n]{0,8}|令和[^，。；\\n]{0,8})\\z");
    /** 材料里日期前面说到的年份：2025年、FY2025；去年、last year 这类说不准是哪一年。 */
    private static final Pattern SOME_YEAR = Pattern.compile("(?<!\\d)((?:19|20)\\d{2})(?!\\d)|[去前上明来來后後]年|(?i:last|previous|next) year");
    /** 从这里起是工具调用：这一段后面全都不动。 */
    private static final Pattern CALL = Pattern.compile("<(?:tool_code|tool_call|function|invoke|code)[\\w]*[\\s>].*", Pattern.DOTALL);
    private static final Pattern HIDDEN = Pattern.compile("<(thinking|artifact|tool_output|revisions-[\\w-]{1,40})[\\s>].*", Pattern.DOTALL);

    /**
     * 这一轮的材料：用户的话、工具结果，以及只写在系统消息里的附件、打开的文档与选中的文字（都在 CDATA 里），还有早先读过、随历史带回来的文件。
     * 系统消息的其余部分（日期表）与模型自己的话不算；只有一样例外：模型以前的回答里连年份一起写着的星期，当时核对过、是有意留下的，算「旁边这么写着」。
     * 用到时才看，只看一次。
     */
    public static final class Sources {
        private static final String DAY = "(\\d{1,2})(?:st|nd|rd|th)?";
        /** 比回答里认得宽：不要求写得规整，多认一处只会少改一处。 */
        private static final Pattern FILE_DATE = Pattern.compile("(?<!\\d)(?:(\\d{4}) ?年 ?)?(\\d{1,2}) ?月 ?(\\d{1,2}) ?[日号號]|(?<!\\d)(\\d{4}) ?[年\\-/.] ?(\\d{1,2}) ?[月\\-/.] ?(\\d{1,2})(?!\\d)"
                + "|\\b(?i:(" + MONTH + ")) " + DAY + "(?:,? (\\d{4}))?(?!\\d)|(?<!\\d)" + DAY + " (?i:(" + MONTH + "))(?:,? (\\d{4}))?(?!\\d)");
        private static final Pattern HAN_DATE = Pattern.compile("(?:([一二][〇○零一二三四五六七八九]{3})年)?([一二三四五六七八九十]{1,3})月([一二三四五六七八九十]{1,3})日");
        /** 贴着日期写的星期：后面（隔几个字、隔一格表格都算）或前面（Tuesday, December 28）。 */
        private static final Pattern THEN_WEEKDAY = Pattern.compile("(?:[ *\\t]*\\|[ *\\t]*|[^\\n。；;|月]{0,16}?)" + A_WEEKDAY);
        /** 星期写在日期的下一行，也是写在旁边；后面紧接着另一个日期的，两个日期都算有它。 */
        private static final Pattern NEXT_LINE_WEEKDAY = Pattern.compile("[^\\n。；;|月]{0,16}\\n\\s{0,8}[^\\n。；;|月\\d]{0,8}?" + A_WEEKDAY);
        private static final Pattern WEEKDAY_FIRST = Pattern.compile(A_WEEKDAY + "[.,，、 （(\\t|]{0,4}(?:the )?\\z");
        /** 文件列表里「更新于」的那一天不是文件里写的日期。 */
        private static final Pattern FILE_ROW = Pattern.compile("(?:更新于|updated) \\d{4}-\\d{2}-\\d{2}");
        /** 一段材料；answer = 模型以前的回答，只取连年份一起写着的星期。 */
        private record Text(String text, boolean answer) {}

        private java.util.function.Supplier<List<Text>> texts;
        /** 材料从头到尾看完了。太长没看、看的时候出了错都不算：没查到不等于没写，什么都不改。 */
        private boolean complete;
        /** 月日（month * 100 + day）→ 写过的年份，0 = 没写年份。 */
        private final Map<Integer, Set<Integer>> years = new HashMap<>();
        /** 没写年份的那些，上文说到的年份，-1 = 说不准是哪一年。 */
        private final Map<Integer, Set<Integer>> maybe = new HashMap<>();
        /** 月日 * 10 + 星期 → 旁边这么写着星期的年份，0 = 没写年份。 */
        private final Map<Integer, Set<Integer>> written = new HashMap<>();

        public Sources(List<ChatMessage> messages) {
            List<ChatMessage> now = new ArrayList<>(messages);   // 之后加进来的不算
            texts = () -> textsOf(now);
        }

        static Sources ofTexts(String... texts) {
            Sources s = new Sources(List.of());
            s.texts = () -> java.util.Arrays.stream(texts).map(t -> new Text(t, false)).toList();
            return s;
        }

        /** 以前的回答 = 用户最后一句话之前、第一次调工具之前的模型消息；其余是这一轮的（没核对过的文档正文、手机上正要核对的那条）。 */
        private static List<Text> textsOf(List<ChatMessage> messages) {
            int now = messages.size();
            while (now > 0 && !(messages.get(now - 1) instanceof UserMessage)) now--;
            List<Text> out = new ArrayList<>();
            for (int i = 0; i < messages.size(); i++) {
                ChatMessage m = messages.get(i);
                for (String t : textsOf(m)) if (t != null) out.add(new Text(t, false));
                if (m instanceof ToolExecutionResultMessage || m instanceof AiMessage call && call.hasToolExecutionRequests()) now = 0;
                if (i < now && m instanceof AiMessage a && a.text() != null) out.add(new Text(a.text(), true));
            }
            return out;
        }

        private static List<String> textsOf(ChatMessage message) {
            if (message instanceof UserMessage u) {
                return u.contents().stream().filter(TextContent.class::isInstance).map(c -> ((TextContent) c).text()).toList();
            }
            if (message instanceof ToolExecutionResultMessage t) return List.of(t.text());
            List<String> out = new ArrayList<>();
            if (message instanceof SystemMessage s) between(s.text(), "<![CDATA[", "]]>", out);
            if (message instanceof AiMessage a && a.text() != null) {
                between(a.text(), "<![CDATA[", "]]>", out);
                between(a.text(), "[Earlier result of ", "[End of earlier result]", out);
            }
            return out;
        }

        private static void between(String text, String open, String close, List<String> out) {
            for (int at = text.indexOf(open); at >= 0; at = text.indexOf(open, at)) {
                int end = text.indexOf(close, at += open.length());
                out.add(text.substring(at, end < 0 ? text.length() : end));
                if (end < 0) return;
            }
        }

        synchronized Sources read() {
            if (texts == null) return this;
            var from = texts;
            texts = null;
            List<Text> all = from.get();
            if (all.stream().mapToLong(t -> t.text().length()).sum() > MAX_SOURCES) return this;
            for (Text source : all) {
                String text = source.text();
                for (String own : List.of("—— 以下由系统按日历算出", "— Computed by the system from the calendar")) text = withoutOurList(text, own);
                text = FILE_ROW.matcher(DateFacts.halfWidth(text)).replaceAll("");
                text = HAN_DATE.matcher(text).replaceAll(m -> (m.group(1) == null ? "" : han(m.group(1)) + "年") + han(m.group(2)) + "月" + han(m.group(3)) + "日");
                int taken = 0;   // 已经算给前一个日期的星期到哪里为止
                for (Matcher m = FILE_DATE.matcher(text); m.find(); ) {
                    int g = m.group(2) != null ? 1 : m.group(4) != null ? 4 : m.group(7) != null ? 7 : 10;
                    int y = number(m.group(g == 7 ? 9 : g == 10 ? 12 : g)), month = g == 7 ? month(m.group(7)) : g == 10 ? month(m.group(11)) : number(m.group(g + 1)), day = number(m.group(g == 7 ? 8 : g == 10 ? 10 : g + 2));
                    if (date(y == 0 ? 2024 : y, month, day) == null) continue;
                    if (source.answer() && y == 0) continue;
                    int md = month * 100 + day;
                    if (!source.answer()) years.computeIfAbsent(md, k -> new HashSet<>()).add(y);
                    if (y == 0) {
                        Set<Integer> like = maybe.computeIfAbsent(md, k -> new HashSet<>());
                        if (like.size() < 8) for (Matcher s = SOME_YEAR.matcher(text.substring(Math.max(0, m.start() - 120), m.start())); s.find(); ) like.add(s.group(1) == null ? -1 : number(s.group(1)));
                    }
                    Matcher before = WEEKDAY_FIRST.matcher(text.substring(Math.min(m.start(), Math.max(taken, m.start() - 20)), m.start()));
                    if (before.find()) written.computeIfAbsent(md * 10 + weekday(before.group(1), before.group(2)), k -> new HashSet<>()).add(y);
                    Matcher after = THEN_WEEKDAY.matcher(text).region(m.end(), Math.min(text.length(), m.end() + 28));
                    if (!after.lookingAt()) {
                        Matcher below = NEXT_LINE_WEEKDAY.matcher(text).region(m.end(), Math.min(text.length(), m.end() + 48));
                        if (below.lookingAt()) written.computeIfAbsent(md * 10 + weekday(below.group(1), below.group(2)), k -> new HashSet<>()).add(y);
                        continue;
                    }
                    written.computeIfAbsent(md * 10 + weekday(after.group(1), after.group(2)), k -> new HashSet<>()).add(y);
                    taken = after.end();
                }
            }
            complete = true;
            return this;
        }

        /** 日期清单是我们自己按「离今天最近」算的，不能当年份的依据：去掉标题行与它下面的每一行，一段里有几份去几份。 */
        private static String withoutOurList(String text, String title) {
            StringBuilder out = new StringBuilder();
            int from = 0;
            for (int at = text.indexOf(title); at >= 0; at = text.indexOf(title, from)) {
                out.append(text, from, at);
                do {
                    int next = text.indexOf('\n', at);
                    at = next < 0 ? text.length() : next + 1;
                } while (at < text.length() && (text.startsWith("- ", at) || text.startsWith("今天是", at) || text.startsWith("另有 ", at) || text.startsWith("Today is", at)
                        || Character.isDigit(text.charAt(at)) && text.startsWith(" more dates", text.indexOf(' ', at))));
                from = at;
            }
            return from == 0 ? text : out.append(text, from, text.length()).toString();
        }

        private static int han(String s) {
            if (s.length() == 4) return s.chars().reduce(0, (n, c) -> n * 10 + Math.max(0, "〇一二三四五六七八九".indexOf(c)));
            int ten = s.indexOf('十');
            if (ten < 0) return "〇一二三四五六七八九".indexOf(s.charAt(s.length() - 1));
            return (ten == 0 ? 1 : "〇一二三四五六七八九".indexOf(s.charAt(0))) * 10 + (ten == s.length() - 1 ? 0 : "〇一二三四五六七八九".indexOf(s.charAt(s.length() - 1)));
        }

        private Set<Integer> years(LocalDate day) {
            return years.getOrDefault(day.getMonthValue() * 100 + day.getDayOfMonth(), Set.of());
        }

        /** 材料里这一天旁边写的就是这个星期，换了写法也算（星期二 = 周二 = Tuesday）；材料没写年份就只看月日。 */
        boolean writes(int year, int month, int day, int said) {
            Set<Integer> y = written.getOrDefault((month * 100 + day) * 10 + said, Set.of());
            return y.contains(0) || y.contains(year);
        }

        /** 材料里没有这一天，却有别的年份的同月同日、正好是这个星期（或说不准是哪一年）：错的可能是年份。 */
        boolean yearLooksWrong(LocalDate date, int said) {
            if (years(date).contains(date.getYear())) return false;
            int md = date.getMonthValue() * 100 + date.getDayOfMonth();
            for (Map<Integer, Set<Integer>> from : List.of(years, maybe)) {
                for (int y : from.getOrDefault(md, Set.of())) {
                    LocalDate other = y > 0 ? date(y, date.getMonthValue(), date.getDayOfMonth()) : null;
                    if (y < 0 || other != null && other.getDayOfWeek().getValue() == said) return true;
                }
            }
            return false;
        }

        /** 这一天材料里没有，差一两天的另一天材料里有、而且正好是回答写的那个星期：错的多半是日期，星期是唯一的迹象。 */
        boolean dateLooksWrong(LocalDate date, int said) {
            if (!years(date).isEmpty()) return false;
            for (int off : new int[] {-2, -1, 1, 2}) {
                LocalDate other = date.plusDays(off);
                Set<Integer> there = years(other);
                if (other.getDayOfWeek().getValue() == said && (there.contains(other.getYear()) || there.equals(Set.of(0)))) return true;
            }
            return false;
        }
    }

    private final Sources sources;
    /** 还没放出的原文；当前行的原文；正在写的标签。 */
    private final StringBuilder in = new StringBuilder(), line = new StringBuilder(), tag = new StringBuilder();
    private String hidden;
    /** startLost：当前行太长，行首已经看不到了。 */
    private boolean off, startLost;
    /** 还没合上的代码记号（`、``、```、~~~）；它是不是独占一行的围栏；是不是在这一行打开的；正在写的一串 ` 或 ~。 */
    private String code;
    private boolean fence, opened;
    private final StringBuilder run = new StringBuilder();
    /** 还没合上的引号，跨行也算：{@link #OPEN} 里每一种各几层；直引号；刚合上的 ’ 可能是 don’t 里的撇号。 */
    private static final String OPEN = "「『“《‘", CLOSE = "」』”》’";
    private final int[] open = new int[OPEN.length()];
    private boolean straight, apostrophe;
    private int length;
    /** 正等着看完这句话的那个括号：已经看到 {@link #in} 的哪里；0 = 没有。 */
    private int seen;

    public WeekdayFix(Sources sources) {
        this.sources = sources;
    }

    /** 整段处理。 */
    public static String fix(String text, Sources sources) {
        if (text == null || text.isEmpty() || sources == null) return text;
        WeekdayFix f = new WeekdayFix(sources);
        return f.feed(text) + f.flush();
    }

    /** 模型的一条回复：正文按 {@link #fix}，工具调用原样；没有改动时就是原来那条。 */
    static AiMessage fix(AiMessage message, Sources sources) {
        String text = message == null ? null : message.text(), fixed = fix(text, sources);
        if (fixed == null || fixed.equals(text)) return message;
        return message.hasToolExecutionRequests() ? AiMessage.from(fixed, message.toolExecutionRequests()) : AiMessage.from(fixed);
    }

    /** 喂一段流式文本，返回此刻可以放出的。 */
    public synchronized String feed(String text) {
        in.append(text);
        return pump(false);
    }

    /** 写完了：剩下的按整段判断后放出。 */
    public synchronized String flush() {
        return pump(true);
    }

    /** 出错或用户停止：这句话没说完，压着的原样放出。 */
    public synchronized String abandon() {
        String rest = in.toString();
        in.setLength(0);
        seen = 0;
        return rest;
    }

    private String pump(boolean end) {
        StringBuilder out = new StringBuilder(in.length());
        int i = 0;
        while (i < in.length()) {
            char c = in.charAt(i);
            if (!off && hidden == null && !literal() && (c == '（' || c == '(' || c == ' ') && dateBefore() != null) {
                String bracket = bracket(i, end);
                if (bracket == null) break;
                if (!bracket.isEmpty()) {
                    int from = i + bracket.length();
                    String fixed = seen > 0 ? "" : decided(bracket, "");
                    if (!fixed.equals(bracket)) {   // 要改：先看完这句话
                        int stop = sentenceEnd(Math.max(from, seen), from, end);
                        if (stop < 0) break;
                        fixed = stop - from >= LOOK ? bracket : decided(bracket, in.substring(from, stop));
                    }
                    seen = 0;
                    out.append(fixed);
                    for (int k = 0; k < bracket.length(); k++) note(bracket.charAt(k));
                    i = from;
                    continue;
                }
            }
            out.append(c);
            note(c);
            i++;
        }
        in.delete(0, i);
        if (seen > 0) seen -= i;
        return out.toString();
    }

    /** 从 i 开始的「（本周日）」，前面可能有一个空格；null = 还没写完，空串 = 不是一个括号。 */
    private String bracket(int i, boolean end) {
        int open = in.charAt(i) == ' ' ? i + 1 : i;
        if (open < in.length() && in.charAt(open) != '（' && in.charAt(open) != '(') return "";
        for (int k = open + 1; k < in.length(); k++) {
            char c = in.charAt(k);
            if (k - i >= HOLD || c == '（' || c == '(' || c == '\n' || c == '<') return "";
            if (c == '）' || c == ')') return in.substring(i, k + 1);
        }
        return end ? "" : null;
    }

    /** 这句话到哪里为止（at 之前的看过了）；-1 = 还没写到。看了 {@link #LOOK} 字还没完就停。 */
    private int sentenceEnd(int at, int from, boolean end) {
        for (; at < in.length() && at - from < LOOK; at++) {
            char c = in.charAt(at);
            if ("\n。；;！!？?<".indexOf(c) >= 0) return at;
            if (c != '.') continue;
            if (at + 1 == in.length() && !end) break;
            if (at + 1 < in.length() && !Character.isWhitespace(in.charAt(at + 1))) continue;
            int word = at;
            while (word > from && Character.isLetter(in.charAt(word - 1))) word--;
            if (word == at || at - word > 3) return at;   // No. / v. / Inc. 不算一句完
        }
        if (at - from >= LOOK || end) return at;
        seen = at;
        return -1;
    }

    /** 放出了一个字：记下原文所在的行、标签与代码块。 */
    private void note(char c) {
        if (++length > MAX_TEXT) off = true;
        if (hidden == null) noteLiteral(c);
        if (c == '\n') {
            line.setLength(0);
            startLost = false;
        } else line.append(c);
        if (line.length() > 2 * LINE) {
            line.delete(0, line.length() - LINE);
            startLost = true;
        }
        if (c == '<') tag.setLength(0);
        if (c == '<' || tag.length() > 0 && tag.length() < LINE) tag.append(c);
        if (c != '>' || tag.length() == 0) return;
        String t = tag.toString();
        tag.setLength(0);
        if (hidden != null) {
            if (t.equals("</" + hidden + ">")) hidden = null;
        } else if (CALL.matcher(t).matches()) off = true;
        else {
            Matcher m = HIDDEN.matcher(t);
            if (m.matches() && !t.endsWith("/>")) hidden = m.group(1);
        }
    }

    /** 代码与引号开合到哪里了；{@link #line} 里还没有这个字。 */
    private void noteLiteral(char c) {
        if (c == '\n') {
            if (code != null && fence && !opened && closes(LINE_START.matcher(line).replaceFirst("").strip())) {
                code = null;
                run.setLength(0);
            }
            opened = false;
        }
        if (run.length() > 0 && c != run.charAt(0)) {
            String mark = run.toString(), before = line.substring(0, Math.max(0, line.length() - mark.length()));
            run.setLength(0);
            if (code == null) {
                boolean starts = !startLost && mark.length() >= 3 && (mark.charAt(0) == '`' ? before.isBlank() : LINE_START.matcher(before).matches());
                if (starts || mark.charAt(0) == '`') {
                    code = mark;
                    fence = starts;
                    opened = c != '\n';
                }
            } else if (!fence && mark.equals(code)) code = null;
        }
        if (c == '`' || c == '~') run.append(c);
        if (code != null) return;
        if (apostrophe && letter(c)) open[OPEN.indexOf('‘')]++;
        apostrophe = false;
        if (c == '"') straight = !straight;
        if (OPEN.indexOf(c) >= 0) open[OPEN.indexOf(c)]++;
        int close = CLOSE.indexOf(c);
        if (close < 0 || open[close] == 0) return;
        open[close]--;
        apostrophe = c == '’' && line.length() > 0 && letter(line.charAt(line.length() - 1));
    }

    /** 围栏只由独占一行、同一种、至少一样长的一串合上。 */
    private boolean closes(String text) {
        return text.length() >= code.length() && text.chars().allMatch(x -> x == code.charAt(0));
    }

    private static boolean letter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /** 在代码或引号里面：照抄的，不动。 */
    private boolean literal() {
        return code != null || straight || java.util.Arrays.stream(open).anyMatch(n -> n > 0);
    }

    /** 刚放出的是一个写着年份的日期。 */
    private Matcher dateBefore() {
        char last = line.length() == 0 ? '\n' : line.charAt(line.length() - 1);
        if (last != '日' && last != '*' && (last < '0' || last > '9')) return null;
        Matcher m = DATE_LAST.matcher(line.substring(Math.max(0, line.length() - TAIL)));
        return m.find() && parts(m)[0] != 0 ? m : null;
    }

    /** 判断时出了什么错都不能坏了这条回答：括号原样放出。 */
    private String decided(String bracket, String right) {
        try {
            return decide(bracket, right);
        } catch (RuntimeException e) {
            log.warn("[WeekdayFix] left as written: {}", LogSafe.why(e));
            return bracket;
        }
    }

    /**
     * @param bracket 「（本周日）」，前面可能有一个空格
     * @param right   它后面、这句话剩下的字；多知道一点只会更不改
     * @return 要放出的：原样，或改对的
     */
    private String decide(String bracket, String right) {
        String b = bracket.strip();
        Matcher is = ONLY_WEEKDAY.matcher(b.substring(1, b.length() - 1)), at = dateBefore();
        if (!is.matches() || at == null) return bracket;
        int[] d = parts(at);
        int said = weekday(is);
        LocalDate date = date(d[0], d[1], d[2]);
        if (date == null || date.getYear() < 1900 || date.getYear() > 2100 || date.getDayOfWeek().getValue() == said) return bracket;
        String left = line.substring(0, line.length() - at.group().length());
        if (startLost || FILE_NAME.matcher(right).find() || NEXT_WEEKDAY.matcher(right).lookingAt() || NOT_OURS.matcher(left).find() || quoted(left) || CITED.matcher(left).find()) return bracket;
        if (aboutTheWeekday(left, at.group() + bracket, right, date, said)) return bracket;
        Sources s = sources.read();
        return !s.complete || s.writes(d[0], d[1], d[2], said) || s.dateLooksWrong(date, said) || s.yearLooksWrong(date, said) ? bracket : right(bracket, is, date);
    }

    private static String right(String bracket, Matcher is, LocalDate date) {
        int open = bracket.charAt(0) == ' ' ? 2 : 1;
        return bracket.substring(0, open) + name(is, date.getDayOfWeek().getValue()) + bracket.charAt(bracket.length() - 1);
    }

    /** 这句话说的就是星期：说它写错了；同一天写了两个星期；同一天写了两遍而且在说改动；别处写着日历上对的那个星期。 */
    private static boolean aboutTheWeekday(String left, String pair, String right, LocalDate date, int said) {
        int from = left.length();
        while (from > 0 && "。；;！!？?".indexOf(left.charAt(from - 1)) < 0) from--;
        String before = PROTOCOL.matcher(left.substring(from)).replaceFirst("");
        if (FLAGGED.matcher(before).find() || FLAGGED.matcher(right).find() || FLAGGED_AFTER.matcher(right).find()) return true;
        String sentence = before + pair + right;
        StringBuilder rest = new StringBuilder();   // 去掉已经跟着日期的那些星期
        int times = 0, from2 = 0;
        for (Matcher m = ANY_DATE.matcher(sentence); m.find(); ) {
            int[] o = parts(m);
            boolean sameDay = o[1] == date.getMonthValue() && o[2] == date.getDayOfMonth() && (o[0] == 0 || o[0] == date.getYear());
            if (sameDay) times++;
            Matcher w = NEXT_WEEKDAY.matcher(sentence).region(m.end(), sentence.length());
            if (!w.lookingAt()) continue;
            if (sameDay && weekday(w.group(1), w.group(2)) != said) return true;
            rest.append(sentence, from2, m.end()).append(' ');
            from2 = w.end();
        }
        if (times > 1 && CHANGED.matcher(sentence).find()) return true;
        rest.append(sentence, from2, sentence.length());
        for (Matcher w = WEEKDAY.matcher(rest); w.find(); ) if (weekday(w.group(1), w.group(2)) == date.getDayOfWeek().getValue()) return true;
        return false;
    }

    /** 到最后一个协议标签为止：标签前面是另一段。<b> 这类排版标签不算，「<b>有误</b>」要看得到。 */
    private static final Pattern PROTOCOL = Pattern.compile("\\A.*</?(?:final|thinking|artifact|process|tool_\\w+)\\b", Pattern.DOTALL);
    private static final Pattern NEXT_WEEKDAY = Pattern.compile("(?:\\*\\*)? ?[（(]?(?:[本这這下]{1,2}(?:[个個]|[周週](?=[周週星礼禮]))?|(?i:this|next) )?" + A_WEEKDAY);

    /** 「>」开头的一行，前面可以有列表记号（- * + 1. 1)，可以套几层）与标签。 */
    private static final Pattern QUOTE_LINE = Pattern.compile("\\A(?:\\s|<[^<>]{1,40}>|(?:[-*+]|\\d{1,9}[.)])(?=[\\s>]))*+>");

    /** 一行开头的列表记号、引用记号与标签。 */
    private static final Pattern LINE_START = Pattern.compile("\\A(?:\\s|<[^<>]{1,40}>|>|(?:[-*+]|\\d{1,9}[.)])(?=\\s))*+");
    /** 缩进四格或一个制表符、又不是列表的一行，是代码。 */
    private static final Pattern INDENTED = Pattern.compile("\\A(?: {4}| {0,3}\\t)\\s*+(?!(?:[-*+•·●○▪◦‣]|\\d{1,9}[.)])\\s|\\d{1,9}、)");

    /** 只看这一行；跨行的见 {@link #literal}。直引号与反引号这里再数一遍：上文多出一个时，合上的那个会被当成打开。 */
    private static boolean quoted(String left) {
        return QUOTE_LINE.matcher(left).find() || INDENTED.matcher(left).find()   // 引用行是照抄的原文，一个字都不动
                || left.chars().filter(c -> c == '"').count() % 2 == 1 || left.chars().filter(c -> c == '`').count() % 2 == 1;
    }

    /** 年（没写为 0）、月、日。 */
    private static int[] parts(Matcher m) {
        if (m.group("m") != null) return new int[] {number(m.group("y")), number(m.group("m")), number(m.group("d"))};
        if (m.group("iy") != null) return new int[] {number(m.group("iy")), number(m.group("im")), number(m.group("id"))};
        if (m.group("mon") != null) return new int[] {number(m.group("ey")), month(m.group("mon")), number(m.group("ed"))};
        return new int[] {number(m.group("ey2")), month(m.group("mon2")), number(m.group("ed2"))};
    }

    private static int number(String s) {
        return s == null ? 0 : Integer.parseInt(s);
    }

    private static int month(String s) {
        return "janfebmaraprmayjunjulaugsepoctnovdec".indexOf(s.substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
    }

    private static int weekday(Matcher in) {
        return weekday(in.group("zd"), in.group("ew"));
    }

    private static int weekday(String zh, String en) {
        return zh != null ? Math.min("一二三四五六日天".indexOf(zh) + 1, 7) : "montuewedthufrisatsun".indexOf(en.substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
    }

    /** 沿用原来的字样：周日 → 周一，Sunday → Monday，Sun → Mon。 */
    private static String name(Matcher in, int day) {
        if (in.group("zd") != null) return in.group("zw") + "一二三四五六日".charAt(day - 1);
        return in.group("ew").endsWith("day") ? EN[day - 1] : EN[day - 1].substring(0, 3);
    }

    private static LocalDate date(int year, int month, int day) {
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException e) {
            return null;
        }
    }
}

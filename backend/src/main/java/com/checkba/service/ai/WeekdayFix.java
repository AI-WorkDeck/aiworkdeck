// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回答里紧跟在日期后面、括号里只有星期的那一处，由程序对照日历（dev-board#2662）：年份有依据就改对，没依据又对不上就去掉括号、留日期，
 * 其余一个字不动。<b>宁可不说，不可说错</b>：不带括号的、表格相邻格的、括号里还有别的话的都不认（重放里会把对的改错）。
 *
 * <p>流式与整段是同一套判断：日期照常流出，只压住它后面的这一个括号，最多 {@link #HOLD} 字；判定只看同一行左边的字与 {@link Sources}。
 */
public final class WeekdayFix {

    /** 没写年份又没有依据的，离今天这么多天以内才去掉星期。 */
    static final int NEAR_DAYS = 45;
    static final int HOLD = 32;
    /** 一段最多看这么长，之后原样放过；材料合计最多看这么长；一行只往左看这么远。 */
    static final int MAX_TEXT = 200_000, MAX_SOURCES = 2_000_000;
    private static final int LINE = 200, TAIL = 48;

    private static final String MONTH = "(?:January|February|March|April|May|June|July|August|September|October|November|December|(?:Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sept?|Oct|Nov|Dec)\\.?)";
    private static final String DATE = "(?<![\\d.\\-/年A-Za-z第])(?:(?:(?<y>\\d{4}) ?年 ?)?(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?日|(?<iy>\\d{4})(?<sep>[-/])(?<im>\\d{1,2})\\k<sep>(?<id>\\d{1,2})"
            + "|(?<mon>" + MONTH + ") (?<ed>\\d{1,2})(?:st|nd|rd|th)?(?:, (?<ey>\\d{4}))?|(?<ed2>\\d{1,2}) (?<mon2>" + MONTH + ")(?: (?<ey2>\\d{4}))?)";
    private static final Pattern ANY_DATE = Pattern.compile(DATE);
    private static final Pattern DATE_LAST = Pattern.compile(DATE + "(?:\\*\\*)?\\z");
    private static final Pattern PAIR = Pattern.compile(DATE + "(?:\\*\\*)? ?[（(](?<in>[^（）()\\n]{1,30})[）)]");
    private static final Pattern ONLY_WEEKDAY = Pattern.compile("(?:(?:[本这這]|下{1,2})(?:[个個]|[周週](?=[周週星礼禮]))?)?(?<zw>周|週|星期|礼拜|禮拜)(?<zd>[一二三四五六日天])"
            + "|(?:(?i:this|next) )?(?<ew>Mon(?:day)?|Tue(?:s|sday)?|Wed(?:nesday)?|Thu(?:r|rs|rsday)?|Fri(?:day)?|Sat(?:urday)?|Sun(?:day)?)\\.?");
    private static final String[] EN = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    /** 转述文件怎么写的，不改。 */
    private static final Pattern CITED = Pattern.compile("(?i)(?:写的是|寫的是|印的是|写着|寫著|写明的是|写成|寫成|印成|误写|誤寫|原文|says?|prints?|printed|states?|reads|written)[^。；\\n]{0,16}\\z");
    /** 农历、民国、「2025或2026年…」这类：不是我们算得出的那一天。 */
    private static final Pattern NOT_OURS = Pattern.compile("(?:[或/、~_]|\\bor |[农農阴陰旧舊佛回藏][历曆][^，。；\\n]{0,12}|民[国國][^，。；\\n]{0,8}|令和[^，。；\\n]{0,8})\\z");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)((?:19|20)\\d{2})(?!\\d)");
    private static final Pattern OTHER_YEAR = Pattern.compile("[去前明后後来來]年|上年|往年|历年|每年|(?i:last|next|previous|every|each) year");
    /** 从这里起是工具调用：这一段后面全都不动。 */
    private static final Pattern CALL = Pattern.compile("<(?:tool_code|tool_call|function|invoke|code)[\\w]*[\\s>].*", Pattern.DOTALL);
    private static final Pattern HIDDEN = Pattern.compile("<(thinking|artifact|tool_output|revisions-[\\w-]{1,40})[\\s>].*", Pattern.DOTALL);

    /** 这一轮的材料：用户的话与工具结果。用到时才看，只看一次。 */
    public static final class Sources {
        private static final Pattern FULL = Pattern.compile("(?<!\\d)(\\d{4}) ?[年\\-/.] ?(\\d{1,2}) ?[月\\-/.] ?(\\d{1,2})(?!\\d)");
        /** 文件列表里「更新于」的那一天不是文件里写的日期。 */
        private static final Pattern FILE_ROW = Pattern.compile("(?:更新于|updated) \\d{4}-\\d{2}-\\d{2}");
        final LocalDate today;
        private List<String> texts;
        /** 写着年份的日期；写过的月日（month * 100 + day，有没有年份都算）；带括号星期的原样写法；其中与日历不符的。 */
        private final Set<LocalDate> dates = new HashSet<>();
        private final Set<Integer> days = new HashSet<>();
        private final Set<String> printed = new HashSet<>();

        public Sources(LocalDate today, List<ChatMessage> messages) {
            this(today, messages.stream().map(Sources::textOf), null);
        }

        private Sources(LocalDate today, java.util.stream.Stream<String> texts, Void unused) {
            this.today = today;
            this.texts = texts.filter(t -> t != null && !t.isEmpty()).toList();
        }

        static Sources ofTexts(LocalDate today, String... texts) {
            return new Sources(today, java.util.Arrays.stream(texts), null);
        }

        private static String textOf(ChatMessage message) {
            if (message instanceof UserMessage u) {
                return String.join("\n", u.contents().stream().filter(TextContent.class::isInstance).map(c -> ((TextContent) c).text()).toList());
            }
            return message instanceof ToolExecutionResultMessage t ? t.text() : null;
        }

        synchronized Sources read() {
            int room = MAX_SOURCES;
            for (int i = texts.size() - 1; i >= 0 && room > 0; room -= texts.get(i).length(), i--) {   // 新的在前
                String text = texts.get(i).substring(0, Math.min(room, texts.get(i).length()));
                // 日期清单是我们自己按「离今天最近」算的，不能当年份的依据
                for (String own : List.of("—— 以下由系统按日历算出", "— Computed by the system from the calendar")) {
                    int at = text.lastIndexOf(own);
                    if (at >= 0) text = text.substring(0, at);
                }
                text = FILE_ROW.matcher(text).replaceAll("");
                for (Matcher m = FULL.matcher(text); m.find(); ) add(date(number(m.group(1)), number(m.group(2)), number(m.group(3))));
                for (Matcher m = ANY_DATE.matcher(text); m.find(); ) {
                    int[] d = parts(m);
                    days.add(d[1] * 100 + d[2]);
                    if (d[0] != 0) add(date(d[0], d[1], d[2]));
                }
                for (Matcher m = PAIR.matcher(text); m.find(); ) {
                    int[] d = parts(m);
                    Matcher in = ONLY_WEEKDAY.matcher(m.group("in"));
                    if (in.matches()) printed.addAll(List.of(d[1] + "-" + d[2] + "/" + m.group("in"), d[1] + "-" + d[2] + "/" + weekday(in)));
                }
            }
            texts = List.of();
            return this;
        }

        private void add(LocalDate date) {
            if (date == null) return;
            dates.add(date);
            days.add(date.getMonthValue() * 100 + date.getDayOfMonth());
        }

        /** 这一天材料里没有，差一两天的另一天材料里有、而且正好是回答写的那个星期：错的多半是日期，星期是唯一的迹象。 */
        boolean dateLooksWrong(LocalDate date, int said) {
            if (days.contains(date.getMonthValue() * 100 + date.getDayOfMonth())) return false;
            for (int off : new int[] {-2, -1, 1, 2}) {
                LocalDate other = date.plusDays(off);
                boolean there = dates.contains(other) || days.contains(other.getMonthValue() * 100 + other.getDayOfMonth())
                        && dates.stream().noneMatch(d -> d.getMonth() == other.getMonth() && d.getDayOfMonth() == other.getDayOfMonth());
                if (there && other.getDayOfWeek().getValue() == said) return true;
            }
            return false;
        }

        /** 材料里写着这一天的完整日期，而且没有别的年份的同月同日。 */
        boolean only(LocalDate date) {
            return dates.contains(date) && dates.stream().noneMatch(d -> !d.equals(date) && d.getMonth() == date.getMonth() && d.getDayOfMonth() == date.getDayOfMonth());
        }
    }

    private final Sources sources;
    private final StringBuilder line = new StringBuilder(), held = new StringBuilder(), tag = new StringBuilder();
    private String hidden;
    private boolean fenced, off;
    private int length;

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
        StringBuilder out = new StringBuilder(text.length() + HOLD);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (off) out.append(c);
            else if (held.length() > 0) hold(c, out);
            else start(c, out);
        }
        return out.toString();
    }

    /** 流结束（写完、出错、停止）：压着的原样放出。 */
    public synchronized String flush() {
        String rest = held.toString();
        held.setLength(0);
        return rest;
    }

    private void start(char c, StringBuilder out) {
        if (!off && (c == '（' || c == '(' || c == ' ') && hidden == null && !fenced && dateBefore() != null) held.append(c);
        else put(c, out);
    }

    private void hold(char c, StringBuilder out) {
        boolean spaceOnly = held.length() == 1 && held.charAt(0) == ' ', open = c == '（' || c == '(';
        if (spaceOnly ? !open : open || c == '\n' || c == '<' || held.length() >= HOLD) {
            release(flush(), out);
            start(c, out);
            return;
        }
        held.append(c);
        if (c == '）' || c == ')') release(decide(flush()), out);
    }

    private void release(String text, StringBuilder out) {
        for (int i = 0; i < text.length(); i++) put(text.charAt(i), out);
    }

    /** 放出一个字，并记下它所在的行、标签与代码块。 */
    private void put(char c, StringBuilder out) {
        out.append(c);
        if (++length > MAX_TEXT) off = true;
        if (c == '\n') line.setLength(0);
        else line.append(c);
        if (line.length() > 2 * LINE) line.delete(0, line.length() - LINE);
        if (c == '`' && line.toString().strip().equals("```")) fenced = !fenced;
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

    private Matcher dateBefore() {
        char last = line.length() == 0 ? '\n' : line.charAt(line.length() - 1);
        if (last != '日' && last != '*' && last != '.' && (last >= 128 || !Character.isLetterOrDigit(last))) return null;
        Matcher m = DATE_LAST.matcher(line.substring(Math.max(0, line.length() - TAIL)));
        return m.find() ? m : null;
    }

    /** @param bracket 压着的「（本周日）」，前面可能有一个空格；返回要放出的：原样、改对的、或空串 */
    private String decide(String bracket) {
        String b = bracket.strip(), inside = b.substring(1, b.length() - 1);
        Matcher in = ONLY_WEEKDAY.matcher(inside), at = dateBefore();
        if (!in.matches() || at == null) return bracket;
        int[] d = parts(at);
        int said = weekday(in);
        String left = line.substring(0, line.length() - (at.end() - at.start()));
        LocalDate date = d[0] != 0 ? date(d[0], d[1], d[2]) : nearest(d[1], d[2]);
        if (date == null || date.getYear() < 1900 || date.getYear() > 2100 || date.getDayOfWeek().getValue() == said) return bracket;
        if (NOT_OURS.matcher(left).find() || quoted(left) || CITED.matcher(left).find()) return bracket;
        Sources s = sources.read();
        if (s.printed.contains(d[1] + "-" + d[2] + "/" + inside) || s.dateLooksWrong(date, said)) return bracket;
        boolean sure = d[0] != 0;
        if (!sure) {
            if (OTHER_YEAR.matcher(left).find()) return bracket;
            for (Matcher y = YEAR.matcher(left); y.find(); ) if (number(y.group(1)) != date.getYear()) return bracket;
            sure = s.only(date) && !s.printed.contains(d[1] + "-" + d[2] + "/" + said);   // 文件也这么印：可能真是别的年份的
            if (!sure && Math.abs(date.toEpochDay() - sources.today.toEpochDay()) > NEAR_DAYS) return bracket;
        }
        return sure ? bracket.substring(0, bracket.indexOf(b) + 1) + name(in, date.getDayOfWeek().getValue()) + b.charAt(b.length() - 1) : "";
    }

    private static boolean quoted(String left) {
        return left.lastIndexOf('「') > left.lastIndexOf('」') || left.lastIndexOf('『') > left.lastIndexOf('』') || left.lastIndexOf('“') > left.lastIndexOf('”')
                || left.lastIndexOf('《') > left.lastIndexOf('》') || left.chars().filter(c -> c == '"').count() % 2 == 1 || left.chars().filter(c -> c == '`').count() % 2 == 1;
    }

    private LocalDate nearest(int month, int day) {
        LocalDate best = null;
        for (int y = sources.today.getYear() - 1; y <= sources.today.getYear() + 1; y++) {
            LocalDate d = date(y, month, day);
            if (d != null && (best == null || distance(d) < distance(best))) best = d;
        }
        return best;
    }

    private long distance(LocalDate d) {
        return Math.abs(d.toEpochDay() - sources.today.toEpochDay());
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
        return in.group("zd") != null ? Math.min("一二三四五六日天".indexOf(in.group("zd")) + 1, 7)
                : "montuewedthufrisatsun".indexOf(in.group("ew").substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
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

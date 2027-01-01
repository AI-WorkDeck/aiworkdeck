// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 交办运行真正读了哪些文件（dev-board#2509）：读取工具（extract_file_text、review_files）执行完时按文件记下读到了还是没读到。
 * 只记登记过的会话（交办运行，{@link #arm}），普通对话一概不记。存成文件时引擎据此写「依据文件」那一行，
 * 不从模型的话里猜。只在内存里（有界）；应用重启后取不到，那一行就不写。
 */
public final class FileReadLedger {

    static final int MAX_CONVERSATIONS = 500;
    static final int MAX_FILES = 2_000;

    /** 一份文件这一次读的结果，由读取工具自己给出（复审 16 R16-1：不看回执文字）。 */
    public enum Outcome {
        /** 读到了文末。 */
        READ,
        /** 读到了一部分（截断，没有读到文末）。 */
        PARTIAL,
        /** 没读到正文。 */
        FAILED
    }

    /**
     * 一次运行的读取结果：read 读到了正文（含只读了一部分的，按第一次读到的先后），partial 是其中没读到文末的，
     * failed 读过但没读到、之后也没读到。schedule：本案的日程和待办（同一张表、一次查询）——TRUE 至少查成过一次，
     * FALSE 查过但都没查成，null 没查。scheduleRanges：查成的那几次各自的日期范围（空 = 没有记到范围，按不限日期算）。
     */
    public record Reads(Set<Long> read, Set<Long> failed, Set<Long> partial, Boolean schedule, Set<DateRange> scheduleRanges) {
        public Reads(Set<Long> read, Set<Long> failed, Set<Long> partial, Boolean schedule) {
            this(read, failed, partial, schedule, Set.of());
        }

        public Reads(Set<Long> read, Set<Long> failed, Set<Long> partial) {
            this(read, failed, partial, null);
        }

        public Reads(Set<Long> read, Set<Long> failed) {
            this(read, failed, Set.of());
        }
    }

    /** 查日程用的日期范围（两端都含）；null = 那一端不限。 */
    public record DateRange(java.time.LocalDate from, java.time.LocalDate to) {
    }

    private static final class Book {
        final Set<DateRange> scheduleRanges = new LinkedHashSet<>();
        /** 模型看到的材料里写着的数（dev-board#2810）：律师的话、日程、读到的文件正文。 */
        final java.util.NavigableSet<java.math.BigDecimal> given = new java.util.concurrent.ConcurrentSkipListSet<>();
        /** 材料里写着的法条与利率、助理本对话里写进各份文件的、整份是助理写的文件（dev-board#2969）。 */
        final Set<LegalSourceCheck.Doc> legal = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Map<Long, Set<LegalSourceCheck.Doc>> own = new java.util.concurrent.ConcurrentHashMap<>();
        final Set<Long> written = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger legalUsed = new java.util.concurrent.atomic.AtomicInteger();
        /** 记满了：出处不全，这个对话以后不再提醒法条与利率。 */
        volatile boolean legalFull;
        final Set<Long> read = new LinkedHashSet<>();
        final Set<Long> failed = new LinkedHashSet<>();
        final Set<Long> partial = new LinkedHashSet<>();
        final Set<Long> whole = new LinkedHashSet<>();
        volatile boolean stopped;
        volatile Boolean schedule;
        /** 只对普通对话有用：从这个对话的第一句起就在记（应用重启过、换过进程的对话不是），才说得出哪份「没打开」。 */
        volatile boolean tracked;
        /** 经别的工具（按路径读、参考资料、编辑器、子任务……）给过模型内容的文件：读了多少说不准，一律不点名。 */
        final Set<Long> touched = new LinkedHashSet<>();
        final Set<String> names = new LinkedHashSet<>();
    }

    private static final Map<String, Book> BOOKS = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Book> eldest) { return size() > MAX_CONVERSATIONS; }
    });

    /**
     * 普通对话与助理对话读过的文件（dev-board#2588）：只用来在日期问题里点名没读、没能读、只读了一部分的文件。
     * 与交办运行的 {@link #BOOKS} 分开——{@link #armed} 会改读取工具的范围，普通对话绝不能被当成交办运行。
     */
    private static final Map<String, Book> CHATS = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Book> eldest) { return size() > MAX_CONVERSATIONS; }
    });

    private FileReadLedger() {}

    /** 这条会话是交办运行：开始记。重复登记不清空已记的。 */
    public static void arm(String conversationId) {
        if (conversationId != null) BOOKS.computeIfAbsent(conversationId, k -> new Book());
    }

    /** 一份文件读完了：ok = 读到了全文。没登记的会话记在 {@link #chatReads}。 */
    public static void record(String conversationId, Long fileId, boolean ok) {
        record(conversationId, fileId, ok ? Outcome.READ : Outcome.FAILED);
    }

    /**
     * 一份文件这一次读的结果。读到过的不会再被记成没读到；读到过文末的不会再被记成只读了一部分
     * （分页读到最后一页就算读全）。没登记成交办运行的会话记在另一本账上，见 {@link #chatReads}。
     */
    public static void record(String conversationId, Long fileId, Outcome outcome) {
        if (conversationId == null || fileId == null || outcome == null) return;
        Book book = BOOKS.get(conversationId);
        if (book == null) book = CHATS.computeIfAbsent(conversationId, k -> new Book());
        synchronized (book) {
            if (outcome == Outcome.FAILED) {
                if (!book.read.contains(fileId) && book.failed.size() < MAX_FILES) book.failed.add(fileId);
                return;
            }
            book.failed.remove(fileId);
            if (!book.read.contains(fileId) && book.read.size() >= MAX_FILES) return;
            book.read.add(fileId);
            if (outcome == Outcome.READ) {
                book.whole.add(fileId);
                book.partial.remove(fileId);
            } else if (!book.whole.contains(fileId)) {
                book.partial.add(fileId);
            }
        }
    }

    /** 这条会话是不是登记过的交办运行（读取工具据此只读这次运行给的文件，复审 16 R16-2）。 */
    public static boolean armed(String conversationId) {
        return conversationId != null && BOOKS.containsKey(conversationId);
    }

    /** 这条会话记下的读取结果；没登记过（或应用重启过）返回 null。 */
    public static Reads of(String conversationId) {
        return readsOf(conversationId == null ? null : BOOKS.get(conversationId));
    }

    /** 普通对话 / 助理对话读过的文件（整个对话，不只这一轮）；没读过任何文件时为空的一份。 */
    public static Reads chatReads(String conversationId) {
        Reads reads = readsOf(conversationId == null ? null : CHATS.get(conversationId));
        return reads == null ? new Reads(Set.of(), Set.of()) : reads;
    }

    /** 普通对话里关于「哪些文件读过」所知道的一切；tracked 为 false 时没有记录不等于没读过。 */
    public record Chat(Reads reads, boolean tracked, Set<Long> touched, Set<String> names) {
    }

    /** 一轮普通对话开始：整个对话的第一句才算从头记起。 */
    public static void openChat(String conversationId, boolean firstMessage) {
        if (conversationId == null || !firstMessage || armed(conversationId)) return;
        CHATS.computeIfAbsent(conversationId, k -> new Book()).tracked = true;
    }

    public static Chat chat(String conversationId) {
        Book book = conversationId == null ? null : CHATS.get(conversationId);
        if (book == null) return new Chat(new Reads(Set.of(), Set.of()), false, Set.of(), Set.of());
        synchronized (book) {
            return new Chat(readsOf(book), book.tracked, Set.copyOf(book.touched), Set.copyOf(book.names));
        }
    }

    /** 模型经别的途径拿到过这份文件的内容（ID 或文件名，知道哪个记哪个）。 */
    public static void touch(String conversationId, Long fileId, String fileName) {
        if (conversationId == null || armed(conversationId)) return;
        Book book = CHATS.computeIfAbsent(conversationId, k -> new Book());
        synchronized (book) {
            if (fileId != null && book.touched.size() < MAX_FILES) book.touched.add(fileId);
            if (fileName != null && !fileName.isBlank() && book.names.size() < MAX_FILES) book.names.add(fileName.strip().toLowerCase(java.util.Locale.ROOT));
        }
    }

    /** 跑过说不清读了哪些文件的工具（脚本、插件、全卷宗核对）：这个对话以后不再说哪份「没打开」。 */
    public static void loseTrack(String conversationId) {
        if (conversationId == null || armed(conversationId)) return;
        CHATS.computeIfAbsent(conversationId, k -> new Book()).tracked = false;
    }

    /** 一段材料给了模型：里面的数以后不算「AI 自己算的」。 */
    public static void noteGiven(String conversationId, String text) {
        if (conversationId == null || text == null) return;
        Book book = BOOKS.get(conversationId);
        if (book == null) book = CHATS.computeIfAbsent(conversationId, k -> new Book());
        LateChargeAmounts.collect(text, book.given);
    }

    /** 这条会话的材料里写着的数；没有账（应用重启过）返回 null。 */
    public static java.util.NavigableSet<java.math.BigDecimal> given(String conversationId) {
        if (conversationId == null) return null;
        Book book = BOOKS.get(conversationId);
        if (book == null) book = CHATS.get(conversationId);
        return book == null ? null : book.given;
    }

    /** Office 窗格里打开着的那份：没有文件 ID。 */
    static final Long NO_ID = -1L;
    /** 一个对话的法条与利率账最多用这么多：一份材料算 {@link #DOC_COST} 加它记下的条数，助理写过的一个文件算 1。 */
    static final int MAX_LEGAL = 50_000, DOC_COST = 25;

    private static Book bookOf(String conversationId) {
        Book book = BOOKS.get(conversationId);
        return book != null ? book : CHATS.computeIfAbsent(conversationId, k -> new Book());
    }

    /** 给过模型的材料里的法条与利率（dev-board#2969）；file：出自哪份文件，不是文件、说不出是哪份为 null。助理自己写进这份文件的不算出处，写进别的文件的不相干。 */
    static void noteLegal(String conversationId, Long file, LegalSourceCheck.Doc doc) {
        if (conversationId == null || doc == null || doc.empty()) return;
        Book book = bookOf(conversationId);
        if (file != null) {
            if (book.written.contains(file)) return;
            doc = doc.without(book.own.get(file));
        }
        if (!doc.empty() && !book.legal.contains(doc) && spend(book, DOC_COST + doc.size())) book.legal.add(doc);
    }

    /** 记满了就整本不要、以后也不再记：不能丢掉几份出处还接着说「没有出处」。 */
    private static boolean spend(Book book, int cost) {
        if (book.legalFull) return false;
        if (book.legalUsed.addAndGet(cost) <= MAX_LEGAL) return true;
        book.legalFull = true;
        book.legal.clear();
        book.own.clear();
        book.written.clear();
        return false;
    }

    /** 查来的法条（dev-board#2969）：法律数据库查到的与打开过的官方网页记作出处，搜索摘要与别的网页不算。返回 false：这个工具不是查法律或看网页的。 */
    public static boolean noteLookup(String conversationId, String tool, String argsJson, String output) {
        if ("search_web".equals(tool)) return true;
        if ("browse_url".equals(tool)) {
            if (LegalSourceCheck.officialPage(urlIn(argsJson))) noteLegal(conversationId, null, LegalSourceCheck.fromOfficialPage(output));
            return true;
        }
        if (!LegalSourceCheck.isLegalDatabase(tool)) return false;
        noteLegal(conversationId, null, LegalSourceCheck.fromDatabase(tool, argsJson, output));
        return true;
    }

    private static String urlIn(String argsJson) {
        try {
            return cn.hutool.json.JSONUtil.parseObj(argsJson).getStr("url");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final java.util.regex.Pattern EARLIER_RESULT = java.util.regex.Pattern.compile(
            "(?s)\\[Earlier result of ([A-Za-z0-9_.:-]+), (?:as read|excerpt)[^\\]\\n]*]\\n"
                    + "(?:\\[Call arguments: (\\{[^\\n]*})]\\n)?(.*?)(?:\\n\\[End of earlier result]|\\z)");

    /**
     * 应用重启后账本是空的：前几轮查法律数据库的结果还引在历史回答后面（{@link HistoryReplayShape}），从那里补记；别的工具不补，那里认不出哪份是助理自己写的。
     * law_search 只认紧跟标题行的「[Call arguments: …]」参数行，按 {@link LegalSourceCheck#lawSearchMode} 再判一次检索方式（#3050 第九轮复核 BLOCKING 2）。
     * get_law_article 也只凭参数行补记，法名与条号按 {@link LegalSourceCheck#fromDatabase} 与回执里那一条比对（#2924 r11）。
     */
    static void noteEarlierLookups(String conversationId, String answer) {
        if (answer == null || !answer.contains("[Earlier result of ")) return;
        for (var m = EARLIER_RESULT.matcher(answer); m.find(); ) {
            if (!LegalSourceCheck.isLegalDatabase(m.group(1))) continue;
            // law_search 带着当时的真实参数（HistoryReplayShape 引回语义检索时写的那一行），按同一个方法再判检索方式；
            // 没有参数行的 law_search 不补记。get_law_article 同样只凭参数行补记，所查法名与条号要和回执里那一条对上
            // （#2924 r11 BLOCKING 1）；没有参数行时照旧按无参数补记（记不出条文出处）。其余工具仍按无参数补记
            if ("law_search".equals(m.group(1))) {
                if (m.group(2) != null) noteLookup(conversationId, m.group(1), m.group(2), m.group(3));
            } else if ("get_law_article".equals(m.group(1)) && m.group(2) != null) {
                noteLookup(conversationId, m.group(1), m.group(2), m.group(3));
            } else {
                noteLookup(conversationId, m.group(1), "{}", m.group(2) == null ? m.group(3) : m.group(2) + "\n" + m.group(3));
            }
        }
    }

    /** 这份文件整份是助理在本对话里写的。 */
    static void noteWritten(String conversationId, Long file) {
        if (conversationId == null || file == null) return;
        Book book = bookOf(conversationId);
        if (!book.written.contains(file) && spend(book, 1)) book.written.add(file);
    }

    /** 助理在本对话里动过字的文件。 */
    static Set<Long> ownFiles(String conversationId) {
        Book book = conversationId == null ? null : bookOf(conversationId);
        if (book == null) return Set.of();
        Set<Long> ids = new java.util.HashSet<>(book.written);
        ids.addAll(book.own.keySet());
        return ids;
    }

    /** 助理在本对话里写进 file（说不出是哪份为 null）的字：fresh 写进去的；old 拿来定位的原文，除去它自己写过的，是文件里本来就有的。 */
    static void noteOwnWriting(String conversationId, Long file, String fresh, String old) {
        if (conversationId == null) return;
        noteLegal(conversationId, file, LegalSourceCheck.collect(old, false));
        Book book = bookOf(conversationId);
        LegalSourceCheck.Doc doc = LegalSourceCheck.collect(fresh, false);
        if (file != null && !doc.empty() && spend(book, DOC_COST + doc.size()))
            book.own.computeIfAbsent(file, k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(doc);
    }

    /** 这条会话的法条与利率账；没有账（应用重启过）或记满了返回 null。 */
    public static LegalSourceCheck.Basis legal(String conversationId) {
        if (conversationId == null) return null;
        Book book = BOOKS.get(conversationId);
        if (book == null) book = CHATS.get(conversationId);
        return book == null || book.legalFull ? null : new LegalSourceCheck.Basis(book.legal, book.own, book.written);
    }

    private static Reads readsOf(Book book) {
        if (book == null) return null;
        synchronized (book) {
            return new Reads(Collections.unmodifiableSet(new LinkedHashSet<>(book.read)),
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.failed)),
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.partial)), book.schedule,
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.scheduleRanges)));
        }
    }

    /** 查成的这一次查的是哪段日期。 */
    public static void recordScheduleRange(String conversationId, java.time.LocalDate from, java.time.LocalDate to) {
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        if (book == null) return;
        synchronized (book) {
            book.scheduleRanges.add(new DateRange(from, to));
        }
    }

    /** 交办运行查了一次本案的日程和待办。查成过的不会再被记成没查成。 */
    public static void recordSchedule(String conversationId, boolean ok) {
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        if (book == null) return;
        synchronized (book) {
            if (ok || book.schedule == null) book.schedule = ok;
        }
    }

    /** 一份文件此刻记成什么（复审 17 跟进 G3：读回来却因花费没交给模型时退回原样）：0 没记，1 没读到，2 读了一部分，3 读全了。 */
    public static int stateOf(String conversationId, Long fileId) {
        Book book = conversationId == null || fileId == null ? null : BOOKS.get(conversationId);
        if (book == null) return 0;
        synchronized (book) {
            if (book.whole.contains(fileId)) return 3;
            if (book.read.contains(fileId)) return 2;
            return book.failed.contains(fileId) ? 1 : 0;
        }
    }

    /** 把一份文件退回到 {@link #stateOf} 取到的样子。 */
    public static void restore(String conversationId, Long fileId, int state) {
        Book book = conversationId == null || fileId == null ? null : BOOKS.get(conversationId);
        if (book == null) return;
        synchronized (book) {
            book.read.remove(fileId);
            book.failed.remove(fileId);
            book.partial.remove(fileId);
            book.whole.remove(fileId);
            if (state == 1) book.failed.add(fileId);
            if (state >= 2) book.read.add(fileId);
            if (state == 2) book.partial.add(fileId);
            if (state == 3) book.whole.add(fileId);
        }
    }

    /** 读取因花费停在半路（逐份核查停下，G4）：回报写明没有读完。 */
    public static void markStopped(String conversationId) {
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        if (book != null) book.stopped = true;
    }

    public static boolean stopped(String conversationId) {
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        return book != null && book.stopped;
    }

    public static void forget(String conversationId) {
        if (conversationId != null) BOOKS.remove(conversationId);
    }
}

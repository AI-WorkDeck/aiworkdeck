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
     * failed 读过但没读到、之后也没读到。
     */
    public record Reads(Set<Long> read, Set<Long> failed, Set<Long> partial) {
        public Reads(Set<Long> read, Set<Long> failed) {
            this(read, failed, Set.of());
        }
    }

    private static final class Book {
        final Set<Long> read = new LinkedHashSet<>();
        final Set<Long> failed = new LinkedHashSet<>();
        final Set<Long> partial = new LinkedHashSet<>();
        final Set<Long> whole = new LinkedHashSet<>();
        volatile boolean stopped;
    }

    private static final Map<String, Book> BOOKS = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Book> eldest) { return size() > MAX_CONVERSATIONS; }
    });

    private FileReadLedger() {}

    /** 这条会话是交办运行：开始记。重复登记不清空已记的。 */
    public static void arm(String conversationId) {
        if (conversationId != null) BOOKS.computeIfAbsent(conversationId, k -> new Book());
    }

    /** 一份文件读完了：ok = 读到了全文。没登记的会话不记。 */
    public static void record(String conversationId, Long fileId, boolean ok) {
        record(conversationId, fileId, ok ? Outcome.READ : Outcome.FAILED);
    }

    /**
     * 一份文件这一次读的结果。读到过的不会再被记成没读到；读到过文末的不会再被记成只读了一部分
     * （分页读到最后一页就算读全）。没登记的会话不记。
     */
    public static void record(String conversationId, Long fileId, Outcome outcome) {
        if (conversationId == null || fileId == null || outcome == null) return;
        Book book = BOOKS.get(conversationId);
        if (book == null) return;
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
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        if (book == null) return null;
        synchronized (book) {
            return new Reads(Collections.unmodifiableSet(new LinkedHashSet<>(book.read)),
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.failed)),
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.partial)));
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

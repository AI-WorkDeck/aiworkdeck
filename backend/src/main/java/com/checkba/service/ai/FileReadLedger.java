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

    /** 一次运行的读取结果：read 读到了（按第一次读到的先后），failed 读过但没读到、之后也没读到。 */
    public record Reads(Set<Long> read, Set<Long> failed) {}

    private static final class Book {
        final Set<Long> read = new LinkedHashSet<>();
        final Set<Long> failed = new LinkedHashSet<>();
    }

    private static final Map<String, Book> BOOKS = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Book> eldest) { return size() > MAX_CONVERSATIONS; }
    });

    private FileReadLedger() {}

    /** 这条会话是交办运行：开始记。重复登记不清空已记的。 */
    public static void arm(String conversationId) {
        if (conversationId != null) BOOKS.computeIfAbsent(conversationId, k -> new Book());
    }

    /** 一份文件读完了：ok = 读到了正文。没登记的会话不记。读到过的文件不会再被记成没读到。 */
    public static void record(String conversationId, Long fileId, boolean ok) {
        if (conversationId == null || fileId == null) return;
        Book book = BOOKS.get(conversationId);
        if (book == null) return;
        synchronized (book) {
            if (ok) {
                book.failed.remove(fileId);
                if (book.read.size() < MAX_FILES) book.read.add(fileId);
            } else if (!book.read.contains(fileId) && book.failed.size() < MAX_FILES) {
                book.failed.add(fileId);
            }
        }
    }

    /** 这条会话记下的读取结果；没登记过（或应用重启过）返回 null。 */
    public static Reads of(String conversationId) {
        Book book = conversationId == null ? null : BOOKS.get(conversationId);
        if (book == null) return null;
        synchronized (book) {
            return new Reads(Collections.unmodifiableSet(new LinkedHashSet<>(book.read)),
                    Collections.unmodifiableSet(new LinkedHashSet<>(book.failed)));
        }
    }

    public static void forget(String conversationId) {
        if (conversationId != null) BOOKS.remove(conversationId);
    }
}

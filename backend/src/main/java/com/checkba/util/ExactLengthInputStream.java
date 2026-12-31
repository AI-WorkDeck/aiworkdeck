// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.util;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 读到末尾时字节数必须正好等于预期，少了或多了都抛出，边读边写的一方因此写不成。
 * HttpClient 只核对响应自己声明的长度；以断开连接表示结束的响应、被中间代理重新封装的响应，断在半路读起来与读完一样。
 * 读取中断也抛同一种异常：写入方据此分得清「没收全」与「本机写不进去」。
 */
public final class ExactLengthInputStream extends FilterInputStream {

    /** 没有收到完整的内容。 */
    public static final class IncompleteException extends IOException {
        public IncompleteException(String message, Throwable cause) { super(message, cause); }
    }

    private final long expected;
    private long count;

    public ExactLengthInputStream(InputStream source, long expected) {
        super(source);
        this.expected = expected;
    }

    /** 核对用的大小；读到末尾没抛出，内容就正好是这么多字节。 */
    public long expected() { return expected; }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
        int read;
        try {
            read = in.read(bytes, offset, length);
        } catch (IOException e) {
            throw new IncompleteException("Interrupted after " + count + " of " + expected + " bytes", e);
        }
        if (read > 0) count += read;
        if (count > expected || read < 0 && count != expected) {
            throw new IncompleteException("Received " + count + " bytes, expected " + expected, null);
        }
        return read;
    }

    /** 跳过的也要计数，所以照读。 */
    @Override public long skip(long n) throws IOException {
        return n <= 0 ? 0 : Math.max(0, read(new byte[(int) Math.min(n, 8192)], 0, (int) Math.min(n, 8192)));
    }

    @Override public boolean markSupported() { return false; }
}

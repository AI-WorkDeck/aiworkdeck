// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import java.io.IOException;

/**
 * 带原因代码的资源包安装失败（dev-board#2137，Q 第 6 行）。
 *
 * <p>失败原因原来只有异常消息（LangText 只分中英，网络错误还夹着 "Connection refused" 原文），
 * 阿拉伯语、日语等界面看到的是英文加异常原文。现在状态里另带一个代码，界面按代码用界面语言说明；
 * 消息本身仍写进日志，供排查。
 */
public class PackFailure extends IllegalStateException {

    public static final String NETWORK = "network";
    public static final String INTEGRITY = "integrity";
    public static final String NO_SOURCE = "no_source";
    public static final String UNSUPPORTED = "unsupported";
    public static final String INCOMPATIBLE = "incompatible";
    public static final String DISK = "disk";
    public static final String INTERRUPTED = "interrupted";
    public static final String INTERNAL = "internal";
    public static final String OTHER = "other";

    private final String code;

    public PackFailure(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 失败的原因代码：带代码的取代码；Error 算内部错误；因果链上有 I/O 异常算网络；其余 other。 */
    public static String codeOf(Throwable t) {
        if (t instanceof Error) return INTERNAL;
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof PackFailure f) return f.code();
            if (c instanceof IOException) return NETWORK;
        }
        return OTHER;
    }
}

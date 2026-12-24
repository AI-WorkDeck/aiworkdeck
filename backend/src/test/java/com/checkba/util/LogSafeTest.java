// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import com.checkba.service.platform.GatewayException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 常见故障去掉说明文字后仍查得出原因：类型、固定字段、逐层原因都在，文件名与自由文字不在。 */
class LogSafeTest {

    private static final String MARK = "独特字串QX7319";

    private static void both(Throwable t, String... expected) {
        java.io.StringWriter stack = new java.io.StringWriter();
        LogSafe.trace(t).printStackTrace(new java.io.PrintWriter(stack));
        for (String out : new String[]{LogSafe.why(t), stack.toString()}) {
            for (String e : expected) assertTrue(out.contains(e), e + " | " + out);
            assertFalse(out.contains(MARK), out);
        }
    }

    @Test
    void commonFailuresStayDiagnosable() {
        both(new RuntimeException("保存 " + MARK + " 失败", new SQLException("dup " + MARK, "23505", 7)), "SQLState=23505 code=7");
        both(new RuntimeException(MARK, new SQLException(MARK, "08001")), "SQLState=08001");
        both(new IOException(MARK + ".docx: No space left on device"), "IOException (No space left on device)");
        both(new FileSystemException(MARK, null, "No space left on device"), "FileSystemException (No space left on device)");
        both(new FileNotFoundException("/x/" + MARK + " (Permission denied)"), "(Permission denied)");
        both(new AccessDeniedException("/x/" + MARK), "AccessDeniedException");
        both(new IllegalStateException(MARK, new ConnectException("Connection refused")), "ConnectException (Connection refused)");
        both(new IllegalStateException(MARK, new SocketTimeoutException("Read timed out")), "SocketTimeoutException (Read timed out)");
        both(new HttpServerErrorException(HttpStatus.BAD_GATEWAY, MARK), "HTTP 502");
        both(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, MARK), "kind=UPSTREAM_FAILED");
        assertTrue(LogSafe.why(new IllegalStateException(MARK)).contains(" at LogSafeTest.java:"));
    }
}

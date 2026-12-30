// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import com.checkba.service.platform.GatewayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 常见故障去掉说明文字后仍查得出原因：类型、固定字段、逐层原因都在，文件名与自由文字不在。 */
class LogSafeTest {

    private static final String MARK = "独特字串QX7319";

    private static void both(Throwable t, String... expected) {
        java.io.StringWriter stack = new java.io.StringWriter();
        LogSafe.trace(t).printStackTrace(new java.io.PrintWriter(stack));
        for (String out : new String[]{LogSafe.why(t), LogSafe.why(LogSafe.trace(t)), stack.toString()}) {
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
        both(new IOException("unexpected end of stream on http://" + MARK), "(unexpected end of stream)");
        both(new IOException("Canceled"), "(Canceled)");
        both(new FileSystemException(MARK, null, "磁盘空间不足。"), "(磁盘空间不足)");
        both(new FileSystemException(MARK, null, "另一个程序正在使用此文件，进程无法访问。"), "(另一个程序正在使用此文件)");
        both(new RuntimeException("status code: 404; body: " + MARK), "(status code: 404)");
        both(new HttpServerErrorException(HttpStatus.BAD_GATEWAY, MARK), "HTTP 502");
        both(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, MARK), "kind=UPSTREAM_FAILED");
        assertTrue(LogSafe.why(new IllegalStateException(MARK)).contains(" at LogSafeTest.java:"));
    }

    @Test
    void errorCodesPassAndContentShapedValuesDoNot() {
        for (String ok : List.of("invalid_request_error", "rate_limit_exceeded", "insufficient_quota", "context_length_exceeded", "model_not_found",
                "InvalidParameter", "InvalidApiKey", "Throttling.RateQuota", "DataInspectionFailed", "NoSuchKey", "Arrearage", "server_error",
                "openrouter_credits", "UPSTREAM_FAILED", "error_403", "429", "336003")) {
            assertEquals(ok, LogSafe.token(ok));
        }
        for (String bad : List.of("Zhangsan", "Acme-will-sue-Beta", "11010519491231002X", "91110108MA01ABCD2E", "sk-abc123DEF456",
                "sk-or-v1-0123456789abcdef", "13800138000", "1234567", "2026-12-23", "张三", "invalid Zhangsan", "")) {
            assertEquals("格式不符", LogSafe.token(bad), bad);
            assertEquals("格式不符", LogSafe.requestId(bad), bad);
        }
        for (String ok : List.of("req_7f-3", "req_011CSHoEeqs5C35K2UUqR7Fy", "gen-1727000000-a1B2c3D4e5", "chatcmpl-9x8y7z", "as-4xbq6ek2zv",
                "0f8fad5b-d9cb-469f-a165-70867728950e", "8f1a2b3c4d5e6f70-SJC")) {
            assertEquals(ok, LogSafe.requestId(ok));
        }
        for (String bad : List.of("req_Zhangsan", "req-Acme-will-sue-Beta-1", "req_13800138000", "req_张三1")) {
            assertEquals("格式不符", LogSafe.requestId(bad), bad);
        }
        assertEquals("Together-AI", LogSafe.provider("Together AI"));
        assertEquals("Z.AI", LogSafe.provider("Z.AI"));
        assertEquals("未知供应商", LogSafe.provider("Zhangsan"));
    }

    @Test
    void toolParametersAreWrittenOnlyWhenTheyAreWhatTheyShouldBe() {
        assertEquals("accept_all", LogSafe.choice("accept_all"));
        assertEquals("DEADLINE", LogSafe.choice("DEADLINE"));
        assertEquals("[8 chars]", LogSafe.choice("Zhangsan"));
        assertEquals("null", LogSafe.choice(null));
        assertEquals("__ai_anchor_12", LogSafe.id("__ai_anchor_12"));
        assertEquals("[8 chars]", LogSafe.id("Zhangsan"));
        assertEquals("[11 chars]", LogSafe.id("13800138000"));
        assertEquals("2026-12-23", LogSafe.date("2026-12-23"));
        assertEquals("[14 chars]", LogSafe.date("the day we met"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "GET https://files.example.com/a/b.bin?x-oss-signature-version=OSS4-HMAC-SHA256&x-oss-signature=S3CRETVALUE 失败",
            "GET https://b.oss-cn-beijing.aliyuncs.com/k?Expires=1&OSSAccessKeyId=LTAIS3CRETVALUE&Signature=S3CRETVALUE%3D",
            "出站失败 GET /api/mobile/inbox?token=S3CRETVALUE，下轮重试", "https://h/p?q=张三&token=S3CRETVALUE",
            "token awdt_S3CRETVALUE expired", "awdk_S3CRETVALUE", "key awdai_S3CRETVALUE.",
            "Authorization: Bearer S3CRETVALUE", "Authorization: Basic S3CRETVALUE==", "X-Session-Id: S3CRETVALUE",
            "{\"token\":\"S3CRETVALUE\",\"userId\":3}", "{\\\"accessToken\\\":\\\"S3CRETVALUE\\\"}", "apiKey=S3CRETVALUE",
            "{\"token\" : \"S3CRETVALUE\"}", "{\"token\":  \"S3CRETVALUE\"}", "{\"password\":\"ab,1;2&S3CRETVALUE\"}", "{\"password\":\"a\\\"S3CRETVALUE\"}",
            "{'token': 'S3CRETVALUE'}", "X-Api-Key:  S3CRETVALUE", "X-Api-Key :\tS3CRETVALUE", "session_id=S3CRETVALUE", "token：S3CRETVALUE", "token=123-S3CRETVALUE",
            "Cookie: a=1; session=S3CRETVALUE", "{\"Cookie\" : \"a=1; session=S3CRETVALUE\"}", "Set-Cookie: a=1; Path=/; b=S3CRETVALUE",
            "Authorization: Token S3CRETVALUE", "authorization :  ApiKey S3CRETVALUE", "Authorization: Digest username=\"a\", response=\"S3CRETVALUE\"",
            "GET https://h/p?file=张三离婚协议.docx&token=S3CRETVALUE 失败", "GET /p?q=请把违约金改成三十万&token=S3CRETVALUE",
            "GET /p?q=甲方，张三&token=S3CRETVALUE", "GET /p?q=it's张三&x=S3CRETVALUE", "GET /p?raw&文件=张三.docx&x=S3CRETVALUE",
            "password=S3CRETVALUE", "sk-or-v1-S3CRETVALUE0123", "eyJhbGciOiJIUzI1NiJ9.S3CRETVALUE.S3CRETVALUE"})
    void credentialsAreRemoved(String line) {
        String out = LogSafe.withoutSecrets("before\n" + line + "\nafter\n");
        for (String secret : List.of("S3CRETVALUE", "张三", "违约金")) assertFalse(out.contains(secret), out);
        assertTrue(out.startsWith("before\n") && out.endsWith("\nafter\n"), out);
    }

    @Test
    void textWithoutCredentialsIsLeftAlone() {
        String log = "影像 9 落盘失败\n\tat com.checkba.A.b(A.java:52)\nusage promptTokens=1200 completion_token=33 status=200\n为什么失败? 见下一行 a=b\n";
        assertEquals(log, LogSafe.withoutSecrets(log));
        String lengths = "token=[16 chars] sessionId=[36 chars] {\"completion_token\": 33, \"id\": 7}\ntoken:\n下一行\n";
        assertEquals(lengths, LogSafe.withoutSecrets(lengths));
        assertEquals("GET https://h/a/b.bin?[removed] 403", LogSafe.withoutSecrets("GET https://h/a/b.bin?Signature=abc&Expires=1 403"));
    }

    @Test
    void longLinesAreHandledQuickly() {
        for (String piece : List.of("a", "?", "token", "\\", "\\\"", "token\"", "token=\"\\\"", "-_", "?a", " ")) {
            String line = "password:\"" + piece.repeat(100_000 / piece.length());
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> LogSafe.withoutSecrets(line), piece);
        }
    }
}

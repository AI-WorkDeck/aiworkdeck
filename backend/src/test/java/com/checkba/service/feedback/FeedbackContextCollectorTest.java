// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.util.LogSafe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 日志尾巴随「报告问题」离开本机：文件名、用户写的字、令牌都不带，代码里写死的话、编号与调用栈要留下（dev-board#2939）。 */
class FeedbackContextCollectorTest {

    private static final Logger OURS = LoggerFactory.getLogger("com.checkba.service.Demo");
    private static final Logger LIBRARY = LoggerFactory.getLogger("org.example.Library");
    private final FeedbackContextCollector collector = new FeedbackContextCollector("dev");

    @BeforeEach
    void start() {
        collector.startRecording();
    }

    @AfterEach
    void stop() {
        collector.stopRecording();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "张三离婚协议.docx", "/Users/zhangsan/案件/Acme merger.pdf", "project plan", "contract", "请把违约金改成三十万元", "please change the price",
            "13800138000", "110101199003077777", "123456", "https://b.oss-cn-beijing.aliyuncs.com/k?OSSAccessKeyId=LTAIS3CRETVALUE&Signature=S3CRETVALUE%3D",
            "awdt_S3CRETVALUE", "Bearer S3CRETVALUE", "eyJhbGciOiJIUzI1NiJ9.S3CRETVALUE.S3CRETVALUE", "sk-or-v1-S3CRETVALUE0123",
            "0f8c2f6b5d7e4a1c9b3d2e1f0a9b8c7d", "Zhang San",
            "HTTP 200 code=张三离婚协议.docx type=- requestId=- provider=- body=null", "HTTP 200 code=- type=- requestId=awdt_S3CRETVALUE provider=Zhangsan body=[3 chars]"})
    void variablesNeverLeaveWhereverTheyAreLogged(String value) {
        IOException thrown = new FileNotFoundException(value + " (No such file or directory)");
        OURS.info("打开 {} 完成", value);
        OURS.warn("打开失败: {}", thrown.getMessage());
        OURS.warn("打开失败: {}", thrown.toString());
        OURS.warn("打开失败: {} {}", 7L, List.of(value), new UncheckedIOException(value, thrown));
        OURS.warn("打开失败: {}", Path.of("/a", value));
        OURS.error("打开失败", LogSafe.trace(new IllegalStateException(value, thrown)));
        LIBRARY.error("Cannot open " + value);
        LIBRARY.warn("Cannot open {}", value, thrown);

        String out = collector.backendLogTail();

        assertFalse(out.contains(value), out);
        assertFalse(out.contains("S3CRETVALUE"), out);
        assertEquals(6, out.split("打开", -1).length - 1, out);
    }

    @Test
    void aPhoneNumberKeptAsANumberIsNotWrittenEither() {
        OURS.info("绑定 {}", 13800138000L);
        assertTrue(collector.backendLogTail().endsWith("绑定 [11 chars]\n"));
    }

    @Test
    void whatLocatesTheProblemStays() {
        OURS.warn("手机同步：影像 {} 落盘失败 状态={} 日期={} 开={} 名={} 码={}", 9L, 502, "2026-12-29", true, LogSafe.chars("张三.docx"), "rate_limit_exceeded",
                LogSafe.trace(new IllegalStateException("x", new IOException("张三.docx: No space left on device"))));
        OURS.warn("出错 {}", new IOException("张三.docx").toString());
        OURS.warn("出错 {}", LogSafe.why(new IllegalStateException("张三", new IOException("李四"))));
        OURS.warn("模型 {}", LogSafe.upstream(429, "{\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"张三\"}}", null));
        OURS.warn("模型 {}", LogSafe.upstream(400, "{\"error\":{\"code\":\"张三\",\"type\":\"invalid request error\",\"metadata\":{\"provider_name\":\"李四\"}}}", "req_7f-3"));
        OURS.warn("直接带异常", new IllegalArgumentException("张三"));

        String out = collector.backendLogTail();

        assertTrue(out.contains(" WARN Demo : 手机同步：影像 9 落盘失败 状态=502 日期=2026-12-29 开=true 名=[7 chars] 码=rate_limit_exceeded\n"), out);
        assertTrue(out.contains("\njava.lang.IllegalStateException\n\tat com.checkba.service.feedback.FeedbackContextCollectorTest.whatLocates"), out);
        assertTrue(out.contains("\nCaused by: java.io.IOException (No space left on device)\n"), out);
        assertTrue(out.contains("出错 java.io.IOException [9 chars]\n"), out);
        assertTrue(Pattern.compile("出错 java\\.lang\\.IllegalStateException at FeedbackContextCollectorTest\\.java:\\d+ <- java\\.io\\.IOException\n").matcher(out).find(), out);
        assertTrue(out.contains("模型 HTTP 429 code=rate_limit_exceeded type=- requestId=- provider=- body=["), out);
        assertTrue(out.contains("模型 HTTP 400 code=格式不符 type=invalid request error requestId=req_7f-3 provider=未知供应商 body=["), out);
        assertTrue(out.contains("直接带异常\njava.lang.IllegalArgumentException\n\tat "), out);
        assertFalse(out.contains("张三") || out.contains("李四"), out);
    }

    @Test
    void onlyTheMostRecentLinesAreKept() {
        for (int i = 0; i < 3000; i++) OURS.info("第 {} 行", i);

        String out = collector.backendLogTail();

        assertTrue(out.length() <= SafeLogTail.MAX_CHARS && out.length() > SafeLogTail.MAX_CHARS - 200, "长度 " + out.length());
        assertTrue(out.endsWith("第 2999 行\n"), out.substring(out.length() - 80));
        assertTrue(out.startsWith("20"), "从整行开始");
    }

    @Test
    void oneVeryLongLineDoesNotPushOutTheOthers() {
        OURS.warn("前一行");
        OURS.warn("长".repeat(SafeLogTail.MAX_CHARS + 1));
        OURS.warn("后一行");

        String out = collector.backendLogTail();

        assertTrue(out.contains("前一行\n") && out.contains("长长") && out.endsWith("后一行\n"), "长度 " + out.length());
        assertEquals(3, out.lines().count());
    }

    /** 调试级别的日志可能由用户自己打开，里面带的内容没有逐条看过。 */
    @Test
    void debugLinesAreNotCollected() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) OURS;
        ch.qos.logback.classic.Level before = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.TRACE);
        try {
            OURS.trace("细节一");
            OURS.debug("细节二");
            OURS.info("留下");
        } finally {
            logger.setLevel(before);
        }
        String out = collector.backendLogTail();
        assertFalse(out.contains("细节"), out);
        assertTrue(out.endsWith("留下\n"), out);
    }

    /** 拼进日志句子里的这些只会是编号、类名或写死的话。 */
    private static final Pattern HARMLESS = Pattern.compile("(?:published\\.file\\(\\)\\.getId\\(\\)|file\\.getId\\(\\)|saved\\.getId\\(\\)|id|(?:guard\\.)?conversationId|packId"
            + "|toolObject\\.getClass\\(\\)\\.getName\\(\\)|DAILY_LIMIT_LOG|[+\\s])*");
    /** PdfTools.errorOf 的 prefix 各处都是写死的话；EvalTranscript 只在评测里开。 */
    private static final List<String> REVIEWED = List.of("PdfTools.java:prefix", "EvalTranscript.java:format",
            // 注释里的示例
            "AccountService.java:...");

    /** 写死的那句话会照写出去，所以变量一律用 {} 传，不能用加号拼进句子。 */
    @Test
    void logSentencesAreFixedText() throws IOException {
        List<String> found = new ArrayList<>();
        int calls = 0;
        List<Path> files;
        try (Stream<Path> walk = Files.walk(Path.of("src/main/java"))) {
            files = walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
        Pattern call = Pattern.compile("\\b(?:log|logger|LOG|LOGGER)\\s*\\.\\s*(?:info|warn|error)\\s*\\(");
        for (Path file : files) {
            String source = Files.readString(file);
            for (Matcher m = call.matcher(source); m.find(); ) {
                calls++;
                String rest = firstArgumentWithoutLiterals(source, m.end());
                if (!HARMLESS.matcher(rest).matches() && !REVIEWED.contains(file.getFileName() + ":" + rest.trim())) {
                    found.add(file.getFileName() + ":" + source.substring(0, m.start()).lines().count() + " " + rest.trim());
                }
            }
        }
        assertTrue(calls > 1000, "扫描到的日志语句太少，多半是没扫到源码: " + calls);
        assertEquals(List.of(), found, "变量改用 {} 传；确认只会是编号的，加进 HARMLESS");
    }

    private static String firstArgumentWithoutLiterals(String source, int from) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (int i = from; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"') {
                boolean block = source.startsWith("\"\"\"", i);
                i += block ? 3 : 1;
                while (block ? !source.startsWith("\"\"\"", i) : source.charAt(i) != '"') i += source.charAt(i) == '\\' ? 2 : 1;
                if (block) i += 2;
                continue;
            }
            if (source.startsWith("//", i)) {
                i = source.indexOf('\n', i);
                continue;
            }
            if (depth == 0 && (c == ',' || c == ')')) break;
            if (c == '(') depth++;
            if (c == ')') depth--;
            out.append(c);
        }
        return out.toString();
    }
}

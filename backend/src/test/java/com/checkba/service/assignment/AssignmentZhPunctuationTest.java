// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 交办的中文引号（dev-board#2509 拍摄走查）：简体中文用 “ ”，不用「」——与前端 {@code frontend/scripts/check-zh-punctuation.mjs}
 * 同一条规则（那个脚本只查前端词条，后端的 LangText 文案它看不到，两半曾因此不一致）。
 * 扫 service/assignment 下所有类与 AssignmentTools 的字符串字面量（注释不算）；只给模型看、律师看不到的提示词
 * 在下面逐条列明，可以用「」举例。
 */
class AssignmentZhPunctuationTest {

    private static final Path MAIN = Path.of("src/main/java/com/checkba");

    /** 只发给模型的文字（运行提示、工具说明）：按「文件 + 字面量里的一段」认，新加的字面量不会被顺带放过。 */
    private static final List<String[]> MODEL_ONLY = List.of(
            // 运行提示（AssignmentPrompt.build）：告诉模型正文块第一行写标题行、不写「以下是我的分析」之类的引子
            new String[]{"service/assignment/AssignmentPrompt.java", "第一行是标题行「# 标题」"},
            new String[]{"service/assignment/AssignmentPrompt.java", "不写「以下是我的分析」之类的引子"},
            // create_assignment 的工具说明与参数说明：举例用户的原话
            new String[]{"service/ai/tools/AssignmentTools.java", "（「以后对方每发来新文件，先出摘要和风险清单」「每周一上午出本案进展」"},
            new String[]{"service/ai/tools/AssignmentTools.java", "「每次…都…」「from now on whenever…」"},
            new String[]{"service/ai/tools/AssignmentTools.java", "如「新文件摘要与风险清单」"},
            new String[]{"service/ai/tools/AssignmentTools.java", "如用户说「以后对方每发来新文件，先出摘要和风险清单」"},
            new String[]{"service/ai/tools/AssignmentTools.java", "用户只说「上午」等没给时刻时填 09:00"},
            // 从律师原话里去掉各种引号用的字符集（不是文案）
            new String[]{"service/ai/tools/AssignmentTools.java", "‘’「」『』"},
            // 确认后交给模型的指示：不许说的词
            new String[]{"service/ai/tools/AssignmentTools.java", "不要说「系统」「规则」或「机器人」"});

    @Test
    void userVisibleZhTextOfTheFeatureUsesCurlyQuotes() throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.list(MAIN.resolve("service/assignment"))) {
            s.filter(p -> p.toString().endsWith(".java")).forEach(files::add);
        }
        files.add(MAIN.resolve("service/ai/tools/AssignmentTools.java"));
        assertTrue(files.size() > 10, "found the feature's sources: " + files);
        List<String> problems = new ArrayList<>();
        int allowed = 0;
        for (Path file : files) {
            String rel = MAIN.relativize(file).toString().replace('\\', '/');
            for (String literal : literals(Files.readString(file, StandardCharsets.UTF_8))) {
                if (literal.indexOf('「') < 0 && literal.indexOf('」') < 0) continue;
                if (MODEL_ONLY.stream().anyMatch(e -> e[0].equals(rel) && literal.contains(e[1]))) { allowed++; continue; }
                problems.add(rel + ": " + literal);
            }
        }
        assertEquals(List.of(), problems, "zh-CN text the lawyer can see uses “ ”, not 「」");
        assertEquals(MODEL_ONLY.size(), allowed, "every model-only entry still matches one literal (drop the stale ones)");
    }

    @Test
    void theScannerSeesStringsAndSkipsComments() {
        List<String> found = literals("// 「注释」\n/* 「块注释」 */ String a = \"「字」\"; String b = \"\"\"\n  「文本块」\n  \"\"\"; char c = '\"';");
        assertEquals(2, found.size(), found.toString());
        assertTrue(found.get(0).contains("「字」") && found.get(1).contains("「文本块」"));
    }

    /** Java 源码里的字符串字面量（含文本块），跳过注释与字符字面量。 */
    static List<String> literals(String src) {
        List<String> out = new ArrayList<>();
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int end = src.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (c == '\'') {
                i++;
                while (i < n && src.charAt(i) != '\'') i += src.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else if (src.startsWith("\"\"\"", i)) {
                int end = src.indexOf("\"\"\"", i + 3);
                out.add(src.substring(i + 3, end < 0 ? n : end));
                i = end < 0 ? n : end + 3;
            } else if (c == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && src.charAt(i) != '"') {
                    if (src.charAt(i) == '\\' && i + 1 < n) { sb.append(src, i, i + 2); i += 2; } else sb.append(src.charAt(i++));
                }
                out.add(sb.toString());
                i++;
            } else {
                i++;
            }
        }
        return out;
    }
}

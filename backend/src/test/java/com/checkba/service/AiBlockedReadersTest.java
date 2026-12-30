// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A reminder (dev-board#2801): every source file that calls one of the read methods in {@link #READS} is listed in
 * {@code ai-blocked-readers.txt} with the number of those calls, either under "checks the mark" or under the reason
 * it need not. One more reading call anywhere makes this fail until somebody has looked at it.
 *
 * <p>It compares words, not behaviour. It does not notice a read through any other method, a check that is there but
 * not on the path that reads, or code that gives away only a file name. Those need a reviewer, and
 * {@code AiBlockedFileAcceptanceTest}.
 *
 * <p>If the content can reach a model: call {@link ProjectFileAccessService#canAiRead}, or read through
 * {@link DocumentTextService} / {@code ProjectFileTextExtractor}, which refuse by default.
 */
class AiBlockedReadersTest {

    private static final Pattern READS = Pattern.compile("getFileBytes\\(|\\.load\\(|[rR]esolver\\.resolve\\(|extractBytes\\("
            + "|readBlobAtCommit\\(|torage\\.resolve\\(|extract(?:Plain|Reading)?TextForUser\\(|extractReadingText\\("
            + "|\\bFiles\\.(?:read\\w*|newInputStream|newBufferedReader|lines|walk\\w*|list|newDirectoryStream)\\("
            + "|readArchiveEntry\\(|getFile\\(\\)\\.toPath\\(\\)|new FileInputStream\\(");
    private static final Pattern CHECKS = Pattern.compile("canAiRead|isAiMarked|aiRefusal|aiBlocked|keptFromAi|[tT]oolFileGuard");
    private static final String CHECKED = "[checks the mark]";

    @Test void everyReadingCallIsCountedAndEitherChecksTheMarkOrSaysWhyNot() throws Exception {
        var listed = new TreeMap<String, String>();
        String reason = null;
        for (String line : Files.readAllLines(Path.of("src/test/resources/ai-blocked-readers.txt"))) {
            if (line.isBlank() || line.startsWith("#")) continue;
            if (line.startsWith("[")) reason = line;
            else listed.put(line.substring(0, line.indexOf(' ')), line.substring(line.indexOf(' ') + 1) + (CHECKED.equals(reason) ? " checked" : ""));
        }
        var found = new TreeMap<String, String>();
        try (var sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(source);
                long calls = READS.matcher(code).results().count();
                if (calls > 0) found.put(source.getFileName().toString().replace(".java", ""), calls + (CHECKS.matcher(code).find() ? " checked" : ""));
            }
        }
        assertEquals(String.join("\n", listed.entrySet().stream().map(Object::toString).toList()),
                String.join("\n", found.entrySet().stream().map(Object::toString).toList()),
                "left: ai-blocked-readers.txt; right: the source");
    }
}

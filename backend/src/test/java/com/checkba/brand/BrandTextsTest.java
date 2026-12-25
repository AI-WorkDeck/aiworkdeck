// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Texts name the product with tokens; every token has a value and none reaches a reader. */
class BrandTextsTest {

    private static final Pattern TOKEN = Pattern.compile("\\[\\[(brand|company|support|web|source|data)([.:][a-z]+)?]]");

    @Test
    void everyTokenInOurTextsHasAValue() throws Exception {
        for (String root : List.of("src/main/java", "src/main/resources/prompts", "src/main/resources/static")) {
            try (Stream<Path> files = Files.walk(Path.of(root))) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    if (file.endsWith("BrandConfig.java")) continue;
                    TOKEN.matcher(Files.readString(file)).results().forEach(token -> {
                        for (String locale : List.of("zh-CN", "zh-TW", "en-US")) {
                            assertNotEquals(token.group(), BrandConfig.get().resolve(token.group(), locale), file + ": " + token.group());
                        }
                    });
                }
            }
        }
    }

    /** LangText.of returns its text as it is, because it often contains data of the user. */
    @Test
    void aTextWithATokenIsNotReadThroughLangTextOf() throws Exception {
        Pattern call = Pattern.compile("LangText\\.of\\((?:(?!LangText\\.|;\\s*\\n)[\\s\\S])*?" + TOKEN.pattern());
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java") && !f.endsWith("LangText.java")).toList()) {
                assertFalse(call.matcher(Files.readString(file)).find(), file + ": use LangText.branded");
            }
        }
    }

    @Test
    void messageFilesResolveInEveryLanguage() throws Exception {
        for (String name : List.of("ai-failure-notices", "local-access", "storage", "packs", "tabular", "cloud-billing", "ingestion")) {
            Map<String, Map<String, String>> messages = new ObjectMapper().readValue(
                    Path.of("src/main/resources/i18n/" + name + ".json").toFile(), new com.fasterxml.jackson.core.type.TypeReference<>() { });
            BrandConfig.get().resolveAll(messages).forEach((key, texts) -> texts.forEach((locale, text) ->
                    assertFalse(TOKEN.matcher(text).find(), name + " " + key + " " + locale + ": " + text)));
        }
    }

    @Test
    void anotherBrandUsesItsOwnNamePerLanguage() throws Exception {
        BrandTestSupport.with("acme", () -> {
            assertEquals("请登录 顶点案头 账户", LangText.branded("请登录 [[brand]] 账户", "Sign in to [[brand]]"));
            assertEquals("Sign in to Acme Desk", LangText.en("Sign in to [[brand]]"));
            assertEquals("애크미 데스크를", BrandConfig.get().resolve("[[brand:obj]]", "ko-KR"));
            assertEquals("Acme Desk'in", BrandConfig.get().resolve("[[brand:gen]]", "tr-TR"));
            assertEquals("help@acmedesk.example", LangText.en("[[support.main]]"));
        });
    }

    @Test
    void textsOfUsersThatLookLikeATokenStay() {
        assertEquals("[[note]] [[brand:nothing]] [[cell:1:2:3|x]]", LangText.zh("[[note]] [[brand:nothing]] [[cell:1:2:3|x]]"));
        assertNull(LangText.zh(null));
    }
}

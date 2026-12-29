// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.config.BrandPagesConfig;
import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Names go only into our own texts, escaped for the format, and never leave a token. */
class BrandMessagesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Messages often contain what a user wrote, for example a link in the knowledge base. */
    @Test
    void aMessageLeavesTheTextOfTheUserAlone() {
        assertEquals("已保存 [[company]]", LangText.of("已保存 " + "[[company]]", "Saved [[company]]"));
        assertEquals("[[brand]]", LangText.of(Map.of("zh-CN", "[[brand]]", "en-US", "[[brand]]")));
        assertEquals("请登录 AI WorkDeck", LangText.branded("请登录 [[brand]]", "Sign in to [[brand]]"));
    }

    /** onesite has Chinese and English only: every message of the backend is complete in every language a client may ask for. */
    @Test
    void messagesNeverShowATokenInALanguageTheBrandLacks() throws Exception {
        BrandTestSupport.with("onesite", () -> {
            for (String file : new String[]{"local-access.json", "ai-failure-notices.json", "remote-access.json"}) {
                try (var in = getClass().getResourceAsStream("/i18n/" + file)) {
                    Map<String, Map<String, String>> texts = JSON.readValue(in, new TypeReference<>() { });
                    Map<String, String> english = new java.util.HashMap<>();
                    texts.forEach((key, byLanguage) -> english.put(key, byLanguage.get("en-US")));
                    BrandConfig.get().resolveAll(texts).forEach((key, byLanguage) -> byLanguage.forEach((language, text) -> {
                        assertFalse(text.contains("[["), file + " " + key + " " + language + ": " + text);
                        if (language.equals("ko-KR")) assertEquals(BrandConfig.get().resolve(english.get(key), "en-US"), text);
                    }));
                }
            }
        });
    }

    /** O'Neil & Sons is a valid name; the page and its script must survive it. */
    @Test
    void servedPagesEscapeTheName() throws Exception {
        BrandTestSupport.withChange("acme", brand -> {
            ObjectNode name = (ObjectNode) brand.path("name");
            name.put("full", "O'Neil & <Sons> \"\\");
            ((ObjectNode) name.path("locales")).removeAll();
        }, () -> {
            String js = page("static/tabular-share/share.js");
            assertTrue(js.contains("' · O\\'Neil & \\u003CSons\\u003E \\\"\\\\'"), js.lines().filter(l -> l.contains("Neil")).toList().toString());
            String html = page("static/tabular-share/index.html");
            assertTrue(html.contains("<title>O&#39;Neil &amp; &lt;Sons&gt; &quot;\\ "), html);
        });
    }

    private static String page(String path) throws Exception {
        Resource page = ReflectionTestUtils.invokeMethod(BrandPagesConfig.class, "withNames", new ClassPathResource(path));
        return page.getContentAsString(StandardCharsets.UTF_8);
    }
}

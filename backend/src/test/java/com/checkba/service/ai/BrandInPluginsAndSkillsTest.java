// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.brand.BrandTestSupport;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillProperties;
import com.checkba.service.ai.skill.SkillRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The plugins and skills that come with the app name the brand when they are loaded. */
class BrandInPluginsAndSkillsTest {

    private static final List<String> OURS = List.of("AI WorkDeck", "aiworkdeck.com", "[[");

    @TempDir
    Path plugins;

    @Test
    void bundledPluginsAndSkillsOfTheDefaultBrandAreAsBefore() {
        assertEquals("AI WorkDeck", bundled().get(0).get("author"));
        SkillDefinition skill = skill("plugin-dev");
        assertEquals("AI WorkDeck", skill.getAuthor());
        assertEquals("https://www.aiworkdeck.com", skill.getAuthorUrl());
        assertTrue(skill.getPromptTemplate().contains("你现在是 AI WorkDeck 的插件开发助手"));
        assertEquals("https://github.com/AI-WorkDeck/aiworkdeck", skill("legal-news-review").getAuthorUrl());
    }

    @Test
    void anotherBrandIsNamedEverywhere() throws Exception {
        BrandTestSupport.with("acme", () -> {
            List<Map<String, Object>> bundled = bundled();
            assertFalse(bundled.isEmpty());
            assertTrue(bundled.stream().noneMatch(p -> p.get("id").equals("theme-anime-twilight")), "left out by the brand");
            for (Map<String, Object> plugin : bundled) assertNoneOfOurs(plugin.toString());
            for (String id : List.of("plugin-dev", "cross-border-nda-safe-review", "desensitize")) {
                SkillDefinition skill = skill(id);
                assertEquals("顶点案头", skill.getAuthor());
                assertNoneOfOurs(skill.getDescription() + skill.getDescriptionEn() + skill.getAuthorUrl()
                        + skill.getPromptTemplate() + skill.getPromptTemplateEn());
            }
            assertTrue(skill("plugin-dev").getDescriptionEn().contains("Acme Desk"));
        });
    }

    /** A name with quotes must not break the manifest. */
    @Test
    void namesAreEscapedInJson() throws Exception {
        String json = com.checkba.brand.BrandConfig.get().resolveJson("{\"author\":\"[[brand]]\",\"note\":\"[[unknown]]\"}", "zh-CN");
        assertEquals("{\"author\":\"AI WorkDeck\",\"note\":\"[[unknown]]\"}", json);
    }

    private static void assertNoneOfOurs(String text) {
        for (String ours : OURS) assertFalse(text.contains(ours), ours + " in: " + text);
    }

    private List<Map<String, Object>> bundled() {
        return new PluginBundledInstaller(Mockito.mock(SystemSettingService.class), "../official-plugins", plugins.toString()).available();
    }

    private static SkillDefinition skill(String id) {
        SkillProperties properties = new SkillProperties();
        properties.setDir("skills");
        SkillRegistry registry = new SkillRegistry(properties, null, new PluginService(), null);
        registry.rescan();
        return registry.getSkills().stream().filter(s -> s.getId().equals(id)).findFirst().orElseThrow();
    }
}

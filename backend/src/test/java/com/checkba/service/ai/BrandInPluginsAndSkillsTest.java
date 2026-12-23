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
import org.springframework.test.util.ReflectionTestUtils;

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

    /** The names are in the installed copy: nothing replaces them later. */
    @Test
    void aBundledPluginIsInstalledWithTheNames() throws Exception {
        BrandTestSupport.with("acme", () -> {
            SystemSettingService settings = Mockito.mock(SystemSettingService.class);
            new PluginBundledInstaller(settings, "../official-plugins", plugins.toString()).install("tabular-review");
            Path installed = plugins.resolve("tabular-review");
            assertNoneOfOurs(java.nio.file.Files.readString(installed.resolve("manifest.json")));
            assertTrue(java.nio.file.Files.exists(installed.resolve("l10n/ja-JP.json")));
            assertFalse(java.nio.file.Files.exists(installed.resolve("l10n/de-DE.json")), "acme does not offer German");
        });
    }

    /** Tokens are filled in only in text we ship. */
    @Test
    void aSkillTheUserWroteIsNeverChanged() throws Exception {
        String text = "Keep [[brand]] and [[company]] literally in the client template.";
        Path skill = java.nio.file.Files.createDirectories(plugins.resolve("skills/mine"));
        java.nio.file.Files.writeString(skill.resolve("skill.yml"),
                "id: mine\nname: Mine\ndescription: \"" + text + "\"\ntriggers: [mine]\nauthor: \"[[brand]]\"\n");
        java.nio.file.Files.writeString(skill.resolve("prompt.md"), text);
        java.nio.file.Files.writeString(skill.resolve("prompt.en.md"), text);
        SkillProperties properties = new SkillProperties();
        properties.setDir(plugins.resolve("skills").toString());
        properties.setBuiltinDir(Path.of("skills").toAbsolutePath().toString());
        SkillRegistry registry = new SkillRegistry(properties, null, new PluginService(), null);
        registry.rescan();
        SkillDefinition mine = registry.getSkill("mine").orElseThrow();
        assertEquals(text, mine.getPromptTemplate());
        assertEquals(text, mine.getPromptTemplateEn());
        assertEquals(text, mine.getDescription());
        assertEquals("[[brand]]", mine.getAuthor());
        assertEquals("AI WorkDeck", registry.getSkill("plugin-dev").orElseThrow().getAuthor(), "the shipped skill next to it");
    }

    /** The same for the texts of a plugin somebody else made. */
    @Test
    void thePluginOfSomebodyElseIsNeverChanged() {
        Object plugin = ReflectionTestUtils.invokeMethod(new PluginService(), "parseManifest",
                "{\"id\":\"x\",\"name\":\"Fill [[brand]]\",\"version\":\"1.0.0\"}");
        assertEquals("Fill [[brand]]", ReflectionTestUtils.invokeMethod(plugin, "getName"));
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

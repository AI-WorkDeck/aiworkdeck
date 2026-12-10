// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.controller.ai.SkillController;
import com.checkba.service.ai.skill.SkillProperties;
import com.checkba.service.ai.skill.SkillRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2176: uninstalling a plugin takes its skills, across reload and restart; reinstall brings them back. */
class PluginUninstallSkillsTest {

    @TempDir
    Path tempDir;

    private static class InMemorySettings extends com.checkba.service.SystemSettingService {
        private final java.util.Map<String, String> store = new java.util.HashMap<>();
        InMemorySettings() { super(null); }
        @Override public String get(String key, String defaultValue) { return store.getOrDefault(key, defaultValue); }
        @Override public void set(String key, String value) { store.put(key, value); }
    }

    private static void writeSkill(Path dir, String id) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("skill.yml"), """
                id: %s
                name: %s
                description: test skill
                triggers:
                  - %s
                prompt: prompt.md
                enabled_by_default: false
                languages:
                  - zh-CN
                  - en-US
                """.formatted(id, id, id));
        Files.writeString(dir.resolve("prompt.md"), "prompt");
    }

    private Path pluginsDir() { return tempDir.resolve("plugins"); }

    private void writeLitigationPlugin() throws IOException {
        Path dir = pluginsDir().resolve("litigation-visual");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), """
                {"id":"litigation-visual","name":"Litigation","version":"1.0.27",
                 "permissions":["file_read","file_write","ai"]}
                """);
    }

    private void writeSkillPlugin(String id, String... skills) throws IOException {
        Path dir = pluginsDir().resolve(id);
        Files.createDirectories(dir);
        StringBuilder list = new StringBuilder();
        for (String s : skills) {
            writeSkill(dir.resolve(s), s);
            list.append(list.isEmpty() ? "" : ",").append('"').append(s).append('"');
        }
        Files.writeString(dir.resolve("manifest.json"), """
                {"id":"%s","name":"%s","version":"1.0.0","skills":[%s]}
                """.formatted(id, id, list));
    }

    private record Stack(PluginService plugins, SkillRegistry skills, PluginMarketService market, SkillController controller) {
        boolean lists(String id) {
            return controller.listSkills().stream().anyMatch(v -> v.getId().equals(id));
        }

        List<String> enabledSkills() {
            return controller.listSkills().stream().filter(v -> v.isEnabled()).map(v -> v.getId()).sorted().toList();
        }
    }

    /** One app start: plugin service + skill registry over the same settings store (a restart = a new Stack). */
    private Stack start(InMemorySettings settings) {
        PluginService plugins = new PluginService(settings, pluginsDir().toString());
        plugins.init();
        SkillProperties props = new SkillProperties();
        props.setDir(tempDir.resolve("skills").toString());
        SkillRegistry registry = new SkillRegistry(props, settings, plugins, null);
        registry.init();
        plugins.setSkillRegistry(registry);
        PluginMarketService market = new PluginMarketService("http://registry.test/plugins", "",
                pluginsDir().toString(), plugins, null);
        return new Stack(plugins, registry, market, new SkillController(registry, null, null, null, null, null));
    }

    @Test
    void uninstallingLitigationPluginTakesTheHostSkillItTookOver() throws IOException {
        writeSkill(tempDir.resolve("skills/litigation-visual"), "litigation-visual");
        writeLitigationPlugin();
        InMemorySettings settings = new InMemorySettings();
        Stack app = start(settings);
        // The user installed it from the skill detail too: that flips the skill's own switch on (Neo b2137 row 1).
        app.skills().setEnabled("litigation-visual", true);
        assertEquals(List.of("litigation-visual"), app.enabledSkills());

        app.market().uninstall("litigation-visual");
        assertEquals(List.of(), app.enabledSkills(), "gone right away, without a reload");
        assertFalse(app.lists("litigation-visual"), "not even listed as Off under Installed › Skills");
        assertFalse(app.skills().isAvailable(app.skills().getSkill("litigation-visual").orElseThrow()),
                "the chat can no longer call it");
        app.skills().rescan();
        assertEquals(List.of(), app.enabledSkills(), "gone after a reload");
        assertFalse(app.lists("litigation-visual"), "not listed after a reload");
        Stack afterRestart = start(settings);
        assertEquals(List.of(), afterRestart.enabledSkills(), "gone after a restart");
        assertFalse(afterRestart.lists("litigation-visual"), "not listed after a restart");

        writeLitigationPlugin();
        Stack restarted = start(settings);
        assertEquals(List.of("litigation-visual"), restarted.enabledSkills(),
                "reinstall brings it back: the enabled plugin owns the switch again");
        assertEquals(1, restarted.controller().listSkills().stream()
                .filter(v -> v.getId().equals("litigation-visual")).count(), "no duplicate");
    }

    @Test
    void uninstallingPluginWithSeveralSkillsTakesAllOfThemAndLeavesOthersAlone() throws IOException {
        writeSkillPlugin("multi", "multi-a", "multi-b");
        writeSkillPlugin("other", "other-a");
        InMemorySettings settings = new InMemorySettings();
        Stack app = start(settings);
        app.plugins().setEnabled("multi", true);
        app.plugins().setEnabled("other", true);
        assertEquals(List.of("multi-a", "multi-b", "other-a"), app.enabledSkills());

        app.market().uninstall("multi");
        assertEquals(List.of("other-a"), app.enabledSkills());
        assertEquals(List.of("other-a"), start(settings).enabledSkills(), "after a restart too");
    }
}

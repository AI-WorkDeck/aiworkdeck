// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.service.ai.PluginService;
import com.checkba.service.pack.BuildProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#1941：洁净版不注册被拿掉的插件的同名 skill（随包的 litigation-visual）；标准版照旧注册。 */
class SkillRegistryCleanBuildTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void reset() {
        System.clearProperty(BuildProfile.PROPERTY);
    }

    private SkillRegistry registryWithBundledSkills() {
        SkillProperties props = new SkillProperties();
        props.setDir(tempDir.toString());
        props.setBuiltinDir(Path.of("skills").toAbsolutePath().toString());
        SkillRegistry registry = new SkillRegistry(props, null, new PluginService(), null);
        registry.init();
        return registry;
    }

    @Test
    void standardBuildRegistersTheLitigationVisualSkill() {
        SkillRegistry registry = registryWithBundledSkills();
        assertTrue(registry.getSkill("litigation-visual").isPresent());
    }

    @Test
    void cleanBuildLeavesItOutAndKeepsTheRest() {
        System.setProperty(BuildProfile.PROPERTY, "clean");
        SkillRegistry registry = registryWithBundledSkills();
        assertTrue(registry.getSkill("litigation-visual").isEmpty());
        assertTrue(registry.getSkill("contract-review").isPresent());
    }
}

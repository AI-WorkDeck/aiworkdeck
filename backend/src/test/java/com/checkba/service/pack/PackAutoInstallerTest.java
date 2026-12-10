// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PackAutoInstallerTest {

    private static SkillDefinition skill(String id, String packId) {
        SkillDefinition s = new SkillDefinition();
        s.setId(id);
        s.setRequiresPack(packId);
        return s;
    }

    @Test
    @DisplayName("四个可选运行时 pack 绝不自动补下——用户明确要求「提示之后才下」")
    void neverAutoInstallsOptionalRuntimePacks() {
        PackProperties props = new PackProperties();
        NativePackService packs = mock(NativePackService.class);
        SkillRegistry skills = mock(SkillRegistry.class);
        when(packs.resourceReady(anyString())).thenReturn(false);
        when(skills.isPackAutoInstallEnabled(anyString())).thenReturn(true);
        when(skills.getSkills()).thenReturn(List.of(
                skill("text-to-speech", "kokoro-runtime"),
                skill("litigation-visual", "litigation-visual")));

        List<String> triggered = new PackAutoInstaller(props, packs, skills).checkAndInstall();

        assertEquals(List.of("litigation-visual"), triggered);
        verify(packs, never()).installAsync(eq("kokoro-runtime"), any());
        verify(packs).installAsync(eq("litigation-visual"), any());
    }

    @Test
    @DisplayName("设置 › 组件「随插件安装」与自动补装同一判据：只列已启用、声明了 pack、且不是可选组件的 skill（1202-0650）")
    void pluginPackSkillsMatchAutoInstallScope() {
        NativePackService packs = mock(NativePackService.class);
        SkillRegistry skills = mock(SkillRegistry.class);
        when(skills.isPackAutoInstallEnabled(anyString())).thenReturn(true);
        when(skills.isPackAutoInstallEnabled("disabled-plugin")).thenReturn(false);
        when(skills.getSkills()).thenReturn(List.of(
                skill("text-to-speech", "kokoro-runtime"),
                skill("plain-skill", null),
                skill("disabled-plugin", "other-pack"),
                skill("litigation-visual", "litigation-visual")));

        List<SkillDefinition> listed = new PackAutoInstaller(new PackProperties(), packs, skills).pluginPackSkills();

        assertEquals(List.of("litigation-visual"), listed.stream().map(SkillDefinition::getId).toList());
    }

    @Test
    @DisplayName("组件「随插件安装」也列出插件已启用、资源包在下载 / 失败过 / 已装的 skill，即便它不在自动补装之列（dev-board#2137）")
    void componentsListAlsoShowsExplicitlyInstalledPacks() {
        NativePackService packs = mock(NativePackService.class);
        SkillRegistry skills = mock(SkillRegistry.class);
        when(skills.getSkills()).thenReturn(List.of(
                skill("litigation-visual", "litigation-visual"),
                skill("never-installed", "quiet-pack"),
                skill("plugin-off", "off-pack"),
                skill("text-to-speech", "kokoro-runtime")));
        when(skills.isPackAutoInstallEnabled(anyString())).thenReturn(false);
        when(skills.isEnabled(anyString())).thenReturn(true);
        when(skills.isEnabled("plugin-off")).thenReturn(false);
        when(packs.status(anyString())).thenAnswer(call -> {
            NativePackService.PackStatus st = new NativePackService.PackStatus();
            String id = call.getArgument(0);
            if (!"quiet-pack".equals(id)) st.setState(NativePackService.STATE_FAILED);
            return st;
        });

        PackAutoInstaller installer = new PackAutoInstaller(new PackProperties(), packs, skills);

        assertEquals(List.of(), installer.pluginPackSkills(), "background downloads are unchanged");
        assertEquals(List.of("litigation-visual"),
                installer.componentsPackSkills().stream().map(SkillDefinition::getId).toList());
    }
}

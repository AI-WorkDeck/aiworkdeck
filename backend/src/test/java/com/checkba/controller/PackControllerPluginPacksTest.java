// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 1202-0650：设置 › 组件里「随插件安装」一栏。出图引擎还在下载或缺失时，这是律师唯一能看到
 * 原因并点重试的地方，所以每种状态都要如实映射。
 */
class PackControllerPluginPacksTest {

    private static SkillDefinition skill(String id, String packId) {
        SkillDefinition s = new SkillDefinition();
        s.setId(id);
        s.setRequiresPack(packId);
        return s;
    }

    private static NativePackService.PackStatus status(String state) {
        NativePackService.PackStatus st = new NativePackService.PackStatus();
        st.setState(state);
        return st;
    }

    private static Map<String, Object> only(List<Map<String, Object>> out) {
        assertEquals(1, out.size());
        return out.get(0);
    }

    private NativePackService packs(NativePackService.PackStatus st, boolean ready) {
        NativePackService packs = mock(NativePackService.class);
        when(packs.status(anyString())).thenReturn(st);
        when(packs.resourceReady(anyString())).thenReturn(ready);
        when(packs.knownSizes(anyString())).thenReturn(new NativePackService.Sizes(120_000_000L, 410_000_000L));
        return packs;
    }

    private static final List<SkillDefinition> LITVIZ = List.of(skill("litigation-visual", "litigation-visual"));

    @Test
    @DisplayName("ready：资源在场（含随包内置）即就绪，带插件名与体积")
    void ready() {
        Map<String, Object> row = only(PackController.pluginPackViews(LITVIZ,
                packs(status(NativePackService.STATE_NOT_INSTALLED), true), s -> "Charts"));
        assertEquals("litigation-visual", row.get("packId"));
        assertEquals(List.of("Charts"), row.get("plugins"));
        assertEquals("ready", row.get("state"));
        assertEquals(120_000_000L, row.get("downloadBytes"));
        assertEquals(410_000_000L, row.get("unpackedBytes"));
    }

    @Test
    @DisplayName("downloading：按字节算百分比；校验/解压阶段同样算在下载中")
    void downloading() {
        NativePackService.PackStatus st = status(NativePackService.STATE_DOWNLOADING);
        st.setBytesDownloaded(30);
        st.setBytesTotal(120);
        Map<String, Object> row = only(PackController.pluginPackViews(LITVIZ, packs(st, false), s -> "Charts"));
        assertEquals("downloading", row.get("state"));
        assertEquals(25, row.get("percent"));

        NativePackService.PackStatus unpacking = status(NativePackService.STATE_INSTALLING);
        unpacking.setPhasePercent(60);
        row = only(PackController.pluginPackViews(LITVIZ, packs(unpacking, false), s -> "Charts"));
        assertEquals("downloading", row.get("state"));
        assertEquals(60, row.get("percent"));
    }

    @Test
    @DisplayName("failed：带后端错误文案；missing：没在装也没装好")
    void failedAndMissing() {
        NativePackService.PackStatus failed = status(NativePackService.STATE_FAILED);
        failed.setError("mirror timed out");
        Map<String, Object> row = only(PackController.pluginPackViews(LITVIZ, packs(failed, false), s -> "Charts"));
        assertEquals("failed", row.get("state"));
        assertEquals("mirror timed out", row.get("error"));

        row = only(PackController.pluginPackViews(LITVIZ,
                packs(status(NativePackService.STATE_NOT_INSTALLED), false), s -> "Charts"));
        assertEquals("missing", row.get("state"));
        assertNull(row.get("error"));
        assertEquals(-1, row.get("percent"));
    }

    @Test
    @DisplayName("同一个 pack 被多个插件需要时只占一行，插件名都列出")
    void groupsPluginsByPack() {
        List<SkillDefinition> skills = List.of(skill("a", "shared-pack"), skill("b", "shared-pack"));
        Map<String, Object> row = only(PackController.pluginPackViews(skills,
                packs(status(NativePackService.STATE_NOT_INSTALLED), false), SkillDefinition::getId));
        assertEquals(List.of("a", "b"), row.get("plugins"));
    }

    @Test
    @DisplayName("没有插件需要资源包时为空列表（前端整栏不显示）")
    void emptyWhenNoPluginNeedsAPack() {
        assertEquals(List.of(), PackController.pluginPackViews(List.of(), mock(NativePackService.class), s -> ""));
    }
}

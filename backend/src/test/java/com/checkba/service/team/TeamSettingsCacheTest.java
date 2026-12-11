// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.team;

import com.checkba.service.SystemSettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 本所工作量看板开关的本机快照（dev-board#1890）：缺字段、非 true 一律按没开。 */
class TeamSettingsCacheTest {

    Map<String, String> store;
    TeamSettingsCache cache;

    @BeforeEach
    void setUp() {
        store = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString()))
                .thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        cache = new TeamSettingsCache(settings);
    }

    @Test
    @DisplayName("从没拉到过团队信息：按没开")
    void defaultsToOff() {
        assertFalse(cache.workloadBoardEnabled());
    }

    @Test
    @DisplayName("官网明确 true 才算开；旧官网缺字段、字符串 \"true\" 都按没开")
    void onlyExplicitTrueCounts() {
        cache.remember(Map.of("id", "t1", "workloadBoardEnabled", true));
        assertTrue(cache.workloadBoardEnabled());

        cache.remember(Map.of("id", "t1"));
        assertFalse(cache.workloadBoardEnabled(), "缺字段要覆盖掉旧的 true");

        cache.remember(Map.of("id", "t1", "workloadBoardEnabled", "true"));
        assertFalse(cache.workloadBoardEnabled());
    }

    @Test
    @DisplayName("退出团队 / 换账户：清回没开")
    void clearResetsToOff() {
        cache.remember(Map.of("workloadBoardEnabled", true));
        cache.clear();
        assertFalse(cache.workloadBoardEnabled());
        assertTrue(cache.shareProjectNames());
    }
}

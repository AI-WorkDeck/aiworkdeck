// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.telemetry;

import com.checkba.service.SystemSettingService;
import com.checkba.service.pack.BuildProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** dev-board#1941：洁净版的匿名统计缺省关闭（律所采购要主动开启）；标准版不变；用户的选择两边都照旧生效。 */
class TelemetrySettingsCleanBuildTest {

    @AfterEach
    void reset() {
        System.clearProperty(BuildProfile.PROPERTY);
    }

    private static TelemetrySettings unset() {
        SystemSettingService s = mock(SystemSettingService.class);
        when(s.get(eq(TelemetrySettings.KEY_ROLLUP), anyString())).thenAnswer(inv -> inv.getArgument(1));
        return new TelemetrySettings(s);
    }

    private static TelemetrySettings chosen(String value) {
        SystemSettingService s = mock(SystemSettingService.class);
        when(s.get(eq(TelemetrySettings.KEY_ROLLUP), anyString())).thenReturn(value);
        return new TelemetrySettings(s);
    }

    @Test
    void standardBuildSharesByDefault() {
        assertTrue(unset().rollupEnabled());
    }

    @Test
    void cleanBuildDoesNotShareUntilTheUserTurnsItOn() {
        System.setProperty(BuildProfile.PROPERTY, "clean");
        assertFalse(unset().rollupEnabled());
        assertTrue(chosen("true").rollupEnabled());
    }

    @Test
    void anExplicitOffStaysOffInTheStandardBuild() {
        assertFalse(chosen("false").rollupEnabled());
    }
}

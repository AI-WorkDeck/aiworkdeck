// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * C45 (D2 audit 11-29): while a case was being shared, the page's version-status poll got 「正在整理版本」 (VERSION_BUSY)
 * ~2.5 times a second; each was logged at WARN with a full stack trace and counted as a telemetry error (84 in 34 s).
 * Busy is an expected answer: it still reaches the page with its kind, but is not an error.
 */
class VersionBusyLoggingTest {
    @Test
    void busyAnswersAreNotCountedAsErrors() {
        TelemetryService telemetry = mock(TelemetryService.class);
        VersionController controller = new VersionController(mock(ProjectRepoService.class), mock(WorkSessionService.class),
                mock(com.checkba.service.ProjectMemberService.class), mock(com.checkba.service.UserService.class),
                mock(com.checkba.service.ProjectFileService.class), telemetry, mock(VersionLifecycleService.class));

        var body = controller.onVersionError(VersionException.busy("正在整理版本，请稍后重试")).getBody();
        assertEquals(1, body.get("code"));
        assertEquals("VERSION_BUSY", body.get("kind"));
        verify(telemetry, never()).record(eq("version.op"), argThat((Map<String, Object> m) -> "error".equals(m.get("op"))));

        controller.onVersionError(new VersionException("boom"));
        verify(telemetry).record(eq("version.op"), argThat((Map<String, Object> m) -> "error".equals(m.get("op"))));
    }
}
